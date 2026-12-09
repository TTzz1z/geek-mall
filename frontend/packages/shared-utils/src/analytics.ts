export const ANALYTICS_SESSION_HEADER = 'X-Analytics-Session-Id'

export function newUuid(): string {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  const bytes = new Uint8Array(16)
  if (globalThis.crypto?.getRandomValues) {
    globalThis.crypto.getRandomValues(bytes)
  } else {
    // Some mini-program runtimes lack Web Crypto. These IDs confer no authority.
    for (let i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256)
  }
  bytes[6] = (bytes[6] & 15) | 64
  bytes[8] = (bytes[8] & 63) | 128
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

export interface CheckoutAttribution {
  aiTurnId?: string
  exposureId?: string
}

export function createAnalyticsSession(scope: string) {
  const key = `geek.analytics.${scope}`
  let state: { identity: string; id: string; attribution: CheckoutAttribution } | undefined
  try {
    const stored = JSON.parse(globalThis.sessionStorage?.getItem(key) || 'null')
    if (stored && typeof stored.identity === 'string' &&
        /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(stored.id)) {
      state = { ...stored, attribution: stored.attribution ?? {} }
    }
  } catch { /* storage is optional */ }

  function persist() {
    try {
      globalThis.sessionStorage?.setItem(key, JSON.stringify(state))
    } catch { /* storage is optional */ }
  }

  function rotate(identity = '') {
    state = { identity, id: newUuid(), attribution: {} }
    persist()
    return state.id
  }

  function id(identity: string) {
    return state?.identity === identity ? state.id : rotate(identity)
  }

  return {
    id,
    rotate,
    attribution(identity: string) {
      id(identity)
      return { ...state!.attribution }
    },
    record(identity: string, expectedSession: string, proof: CheckoutAttribution) {
      if (id(identity) !== expectedSession) return
      state!.attribution = { ...state!.attribution, ...proof }
      persist()
    }
  }
}
