import { randomUUID } from 'node:crypto'
import { decode, encode, maxRequestBytes, validInput } from './adapters.js'
import { permitted, registry } from './policy.js'
import { post } from './transport.js'
import type {
  FailureCode, InputPart, ModelConnection, ModelEvent, ModelRequest, ModelResult, ModelTask,
} from '../../../../packages/contracts/model.js'

export interface GatewayOptions {
  readonly connections: readonly ModelConnection[]
  readonly allowExternal?: boolean
  readonly timeoutMs?: number
  /** Must authorize the current actor and construct a fresh task snapshot on each invocation. */
  readonly loadTask: (taskId: string, signal: AbortSignal) => Promise<ModelTask | null>
  readonly readCredential: (ref: string, signal: AbortSignal) => Promise<string | null>
  readonly onEvent?: (event: ModelEvent) => void
}

export function createModelGateway(options: GatewayOptions) {
  const approved = registry(options.connections)
  const { loadTask, readCredential, onEvent, timeoutMs = 30_000 } = options
  const allowExternal = options.allowExternal === true
  if (!Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 300_000) {
    throw new TypeError('Invalid gateway deadline')
  }

  return async function infer(request: ModelRequest): Promise<ModelResult> {
    const started = performance.now()
    const requestId = randomUUID()
    const fail = (code: FailureCode): ModelResult => ({ ok: false, requestId, code })
    const controller = new AbortController()
    const { signal } = controller
    const expired = () => signal.aborted || performance.now() - started >= timeoutMs
    let selected: ModelConnection | undefined

    async function execute(): Promise<ModelResult> {
      const { taskId, connectionId } = request
      if (typeof taskId !== 'string' || !taskId.trim()) return fail('INVALID_INPUT')
      const task = await loadTask(taskId, signal)
      if (expired()) return fail('TIMEOUT')
      if (!task) return fail('DENIED')
      const explicit = connectionId !== undefined
      const c = approved.get(explicit ? connectionId : task.primaryId)
      if (!c) return fail('DENIED')
      selected = c
      if (!Array.isArray(task.parts) || task.parts.length > 64) return fail('INVALID_INPUT')
      // Freeze the values we inspect before awaiting credential I/O. Only adapter fields are sent.
      const parts: InputPart[] = task.parts.map(part => ({ ...part }))
      if (!permitted(task, parts, c, explicit, allowExternal)) return fail('DENIED')
      if (!validInput(parts)) return fail('INVALID_INPUT')
      if (c.vision !== true && parts.some(p => p.kind === 'image')) return fail('CAPABILITY_MISMATCH')
      const { path, body } = encode(c, parts)
      if (Buffer.byteLength(body) > maxRequestBytes) return fail('INVALID_INPUT')

      let token: string | null = null
      if (c.credentialRef !== undefined) {
        if (expired()) return fail('TIMEOUT')
        try {
          token = await readCredential(c.credentialRef, signal)
        } catch {
          return fail('CREDENTIAL_UNAVAILABLE')
        }
        if (typeof token !== 'string' || !/^[!-~]+$/.test(token)) return fail('CREDENTIAL_UNAVAILABLE')
      }
      if (expired()) return fail('TIMEOUT')
      const response = await post(c.origin, path, body, token, signal)
      const text = response === null ? null : decode(c, response)
      if (text === null || (token && text.includes(token))) return fail('INVALID_RESPONSE')
      return { ok: true, requestId, text }
    }

    // Bound even an unresponsive task/secret resolver. Late resolutions cannot start a request.
    const timeout = setTimeout(() => controller.abort(), timeoutMs)
    const deadline = new Promise<ModelResult>(resolve => {
      signal.addEventListener('abort', () => resolve(fail('TIMEOUT')), { once: true })
    })
    let result: ModelResult
    try {
      result = await Promise.race([execute(), deadline])
    } catch {
      result = fail('UNAVAILABLE')
    } finally {
      clearTimeout(timeout)
    }
    if (expired()) result = fail('TIMEOUT')
    const event: ModelEvent = {
      requestId, connectionId: selected?.id ?? null, model: selected?.model ?? null,
      status: result.ok ? 'OK' : result.code, elapsedMs: Math.round(performance.now() - started),
    }
    // Telemetry is best effort. It must not turn a completed request into an automatic retry.
    if (onEvent) void Promise.resolve().then(() => onEvent(event)).catch(() => {})
    return result
  }
}
