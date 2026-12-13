/** Only these two selectors come from the caller. Data and policy are resolved server-side. */
export interface ModelRequest {
  readonly taskId: string
  readonly connectionId?: string
}

export type InputPart =
  | { readonly kind: 'text'; readonly classification: string; readonly text: string }
  | { readonly kind: 'image'; readonly classification: string; readonly mime: 'image/png' | 'image/jpeg'; readonly base64: string }

/** A freshly authorized input snapshot. Never deserialize this from a client or model response. */
export interface ModelTask {
  readonly purpose: 'clinical' | 'public' | 'synthetic'
  readonly primaryId: string
  readonly allowedIds: readonly string[]
  readonly permitExternal?: boolean
  readonly parts: readonly InputPart[]
}

export interface ModelConnection {
  readonly id: string
  readonly zone: 'hospital' | 'external' | 'personal'
  readonly protocol: 'openai-chat' | 'ollama-chat'
  readonly origin: string
  readonly model: string
  readonly vision?: boolean
  readonly credentialRef?: string
}

export type FailureCode = 'DENIED' | 'INVALID_INPUT' | 'CAPABILITY_MISMATCH' |
  'CREDENTIAL_UNAVAILABLE' | 'TIMEOUT' | 'UNAVAILABLE' | 'INVALID_RESPONSE'

export type ModelResult = { readonly requestId: string } & (
  | { readonly ok: true; readonly text: string }
  | { readonly ok: false; readonly code: FailureCode }
)

/** Safe operational metadata, not a copy of the request, response or exception. */
export interface ModelEvent {
  readonly requestId: string
  readonly connectionId: string | null
  readonly model: string | null
  readonly status: 'OK' | FailureCode
  readonly elapsedMs: number
}
