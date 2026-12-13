import { request as requestHttp, type IncomingMessage } from 'node:http'
import { request as requestHttps } from 'node:https'

const maxResponseBytes = 1024 * 1024

/** One bounded POST. Node's native clients do not follow redirects. Never forward response headers. */
export async function post(origin: string, path: string, body: string, token: string | null,
                           signal: AbortSignal): Promise<string | null> {
  const url = new URL(path, origin)
  const request = url.protocol === 'https:' ? requestHttps : requestHttp
  const response = await new Promise<IncomingMessage>((resolve, reject) => {
    const req = request(url, {
      method: 'POST',
      agent: false,
      ...(url.protocol === 'https:' ? { rejectUnauthorized: true } : {}),
      signal,
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(body),
        ...(token ? { Authorization: 'Bearer ' + token } : {}),
      },
    }, resolve)
    req.on('error', reject)
    req.end(body)
  })
  try {
    if (response.statusCode !== 200) throw new Error('Upstream unavailable')
    if (!/^application\/json(?:;|$)/i.test(response.headers['content-type'] ?? '')) return null
    const chunks: Buffer[] = []
    let length = 0
    for await (const chunk of response) {
      length += chunk.length
      if (length > maxResponseBytes) return null
      chunks.push(chunk)
    }
    try {
      return new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks))
    } catch {
      return null
    }
  } finally {
    response.destroy()
  }
}
