import type { InputPart, ModelConnection } from '../../../../packages/contracts/model.js'

export const maxRequestBytes = 8 * 1024 * 1024

export function validInput(parts: readonly InputPart[]): boolean {
  let bytes = 0
  for (const part of parts) {
    if (part.kind === 'text') {
      if (typeof part.text !== 'string' || !part.text.length) return false
      bytes += Buffer.byteLength(part.text)
    } else if (part.kind === 'image') {
      if (part.mime !== 'image/png' && part.mime !== 'image/jpeg') return false
      const data = part.base64
      if (typeof data !== 'string' || !data.length || data.length > maxRequestBytes ||
          Buffer.from(data, 'base64').toString('base64') !== data) return false
      bytes += data.length
    } else {
      return false
    }
    if (bytes > maxRequestBytes) return false
  }
  return parts.length > 0
}

export function encode(connection: ModelConnection, parts: readonly InputPart[]) {
  const model = connection.model
  if (connection.protocol === 'ollama-chat') {
    const messages = parts.map(part => part.kind === 'text'
      ? { role: 'user', content: part.text }
      : { role: 'user', content: '', images: [part.base64] })
    return { path: '/api/chat', body: JSON.stringify({ model, stream: false, messages }) }
  }
  const content = parts.map(part => part.kind === 'text'
    ? { type: 'text', text: part.text }
    : { type: 'image_url', image_url: { url: 'data:' + part.mime + ';base64,' + part.base64 } })
  return {
    path: '/v1/chat/completions',
    body: JSON.stringify({ model, stream: false, messages: [{ role: 'user', content }] }),
  }
}

export function decode(connection: ModelConnection, body: string): string | null {
  try {
    const data = JSON.parse(body)
    if (!data || data.error != null) return null
    let message: { role?: unknown; content?: unknown } | undefined
    if (connection.protocol === 'ollama-chat') {
      if (data.done !== true || (data.done_reason !== undefined && data.done_reason !== 'stop')) return null
      message = data.message
    } else {
      const choice = Array.isArray(data.choices) && data.choices[0]
      if (!choice || (choice.finish_reason !== undefined && choice.finish_reason !== 'stop')) return null
      message = choice.message
    }
    if (!message || (message.role !== undefined && message.role !== 'assistant')) return null
    const text = message.content
    return typeof text === 'string' && text.trim().length > 0 ? text : null
  } catch {
    return null
  }
}
