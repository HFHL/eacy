import { isIPv4 } from 'node:net'
import type { InputPart, ModelConnection, ModelTask } from '../../../../packages/contracts/model.js'

const id = /^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$/
const privateV4 = /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/

function approvedOrigin(c: ModelConnection): boolean {
  let url: URL
  try {
    url = new URL(c.origin)
  } catch {
    return false
  }
  // Exact origins only. Neither credentials, paths, query parameters nor fragments are accepted.
  if (url.origin !== c.origin || !['http:', 'https:'].includes(url.protocol)) return false
  if (url.hostname === '127.0.0.1') return true
  if (url.protocol !== 'https:') return false
  if (c.zone !== 'hospital') return true
  return isIPv4(url.hostname) && privateV4.test(url.hostname)
}

/** The server registers approved destinations once. No request may add or edit them. */
export function registry(connections: readonly ModelConnection[]) {
  const approved = new Map<string, ModelConnection>()
  const hospitalByOrigin = new Map<string, boolean>()
  const bindingByCredential = new Map<string, ModelConnection>()
  for (const source of connections) {
    const c = Object.freeze({ ...source })
    if (typeof c.id !== 'string' || !id.test(c.id) || approved.has(c.id) ||
        !['hospital', 'external', 'personal'].includes(c.zone) ||
        !['openai-chat', 'ollama-chat'].includes(c.protocol) ||
        typeof c.model !== 'string' || !/^[A-Za-z0-9._:/-]{1,160}$/.test(c.model) ||
        (c.credentialRef !== undefined && (typeof c.credentialRef !== 'string' || !id.test(c.credentialRef))) ||
        !approvedOrigin(c)) {
      throw new TypeError('Invalid model connection configuration')
    }
    const hospital = c.zone === 'hospital'
    if (hospitalByOrigin.has(c.origin) && hospitalByOrigin.get(c.origin) !== hospital) {
      throw new TypeError('Invalid model connection configuration')
    }
    hospitalByOrigin.set(c.origin, hospital)
    if (c.credentialRef !== undefined) {
      const bound = bindingByCredential.get(c.credentialRef)
      if (bound && (bound.origin !== c.origin || bound.zone !== c.zone)) {
        throw new TypeError('Invalid model connection configuration')
      }
      bindingByCredential.set(c.credentialRef, c)
    }
    approved.set(c.id, c)
  }
  return approved
}

export function permitted(task: ModelTask, parts: readonly InputPart[], c: ModelConnection,
                          explicitSelection: boolean, allowExternal: boolean): boolean {
  if (!Array.isArray(task.allowedIds) || !task.allowedIds.includes(c.id)) return false
  if (c.zone === 'hospital') return true
  if (c.zone !== 'external' || !allowExternal || !explicitSelection || task.permitExternal !== true) {
    return false
  }
  const purpose = task.purpose
  return (purpose === 'synthetic' || purpose === 'public') &&
    parts.length > 0 && parts.every(part => part.classification === purpose)
}
