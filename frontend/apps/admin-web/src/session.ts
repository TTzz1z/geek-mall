import { defineStore } from 'pinia'
import { createAnalyticsSession } from '@geek-mall/shared-utils'
import { computed, ref } from 'vue'
import type { AuthPrincipal, TokenPair } from '@geek-mall/api-types'

export const LEGACY_ACCESS_TOKEN_KEY = 'geek.admin.accessToken'
export const LEGACY_REFRESH_TOKEN_KEY = 'geek.admin.refreshToken'
export const PRINCIPAL_STORAGE_KEY = 'geek.admin.principal'
export const SESSION_BROADCAST_CHANNEL = 'geek.admin.session'
export const LOGOUT_SIGNAL_STORAGE_KEY = 'geek.admin.session.logout'
export const CSRF_COOKIE_NAME = 'geek_csrf'

export const adminAnalytics = createAnalyticsSession('admin')
const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080'

// Volatile in-memory fallback for cross-origin local Vite dev only (never persisted to Web Storage).
let memoryAccessToken: string | null = null
let memoryRefreshToken: string | null = null

export interface ClearSessionOptions {
  notifyServer?: boolean
  broadcast?: boolean
}

function safeStorage(kind: 'localStorage' | 'sessionStorage'): Storage | null {
  try {
    const candidate = (typeof window !== 'undefined' ? window[kind] : globalThis[kind]) as Storage | undefined
    if (candidate && typeof candidate.getItem === 'function' && typeof candidate.setItem === 'function' && typeof candidate.removeItem === 'function') {
      return candidate
    }
  } catch {
    // Ignore restricted storage access
  }
  return null
}

export function scrubLegacyTokenStorage(): void {
  const ls = safeStorage('localStorage')
  if (ls) {
    try {
      ls.removeItem(LEGACY_ACCESS_TOKEN_KEY)
      ls.removeItem(LEGACY_REFRESH_TOKEN_KEY)
    } catch {
      // Ignore storage access restrictions
    }
  }
  const ss = safeStorage('sessionStorage')
  if (ss) {
    try {
      ss.removeItem(LEGACY_ACCESS_TOKEN_KEY)
      ss.removeItem(LEGACY_REFRESH_TOKEN_KEY)
    } catch {
      // Ignore storage access restrictions
    }
  }
}

export function readCsrfCookie(cookieHeader?: string): string | null {
  const source = cookieHeader ?? (typeof document !== 'undefined' ? document.cookie : '')
  if (!source) return null
  for (const part of source.split(';')) {
    const idx = part.indexOf('=')
    if (idx <= 0) continue
    const name = part.slice(0, idx).trim()
    if (name === CSRF_COOKIE_NAME) {
      const raw = part.slice(idx + 1).trim()
      if (!raw) return null
      try {
        return decodeURIComponent(raw)
      } catch {
        return raw
      }
    }
  }
  return null
}

function sanitizePrincipal(raw: unknown): AuthPrincipal | null {
  if (!raw || typeof raw !== 'object') return null
  const candidate = raw as Partial<AuthPrincipal>
  if (typeof candidate.userId !== 'number' || typeof candidate.username !== 'string') {
    return null
  }
  return {
    userId: candidate.userId,
    username: candidate.username,
    audience: typeof candidate.audience === 'string' ? candidate.audience : 'BACKOFFICE',
    merchantId: typeof candidate.merchantId === 'number' ? candidate.merchantId : null,
    shopId: typeof candidate.shopId === 'number' ? candidate.shopId : null,
    roles: Array.isArray(candidate.roles) ? candidate.roles.map(String) : [],
    permissions: Array.isArray(candidate.permissions) ? candidate.permissions.map(String) : []
  }
}

function readStoredPrincipal(): AuthPrincipal | null {
  const ls = safeStorage('localStorage')
  if (!ls) return null
  try {
    const raw = ls.getItem(PRINCIPAL_STORAGE_KEY)
    if (!raw) return null
    return sanitizePrincipal(JSON.parse(raw))
  } catch {
    return null
  }
}

function writeStoredPrincipal(principal: AuthPrincipal | null): void {
  const ls = safeStorage('localStorage')
  if (!ls) return
  try {
    if (principal) {
      ls.setItem(PRINCIPAL_STORAGE_KEY, JSON.stringify(principal))
    } else {
      ls.removeItem(PRINCIPAL_STORAGE_KEY)
    }
  } catch {
    // Ignore storage quota / privacy mode errors
  }
}

function postRemoteLogout(accessToken: string | null, refreshToken: string | null, csrfToken: string | null): void {
  if (typeof fetch !== 'function') return
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    'X-Client-Type': 'WEB',
    'X-Analytics-Session-Id': adminAnalytics.id('')
  }
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    headers['X-Request-Id'] = crypto.randomUUID()
  }
  if (accessToken) {
    headers.Authorization = `Bearer ${accessToken}`
  } else if (csrfToken) {
    headers['X-CSRF-Token'] = csrfToken
  }
  const body = refreshToken ? JSON.stringify({ refreshToken }) : '{}'
  void fetch(`${API_BASE_URL}/api/v1/auth/logout`, {
    method: 'POST',
    credentials: 'include',
    headers,
    body
  }).catch(() => {
    // Best-effort revocation; local session is already cleared
  })
}

export const useSessionStore = defineStore('session', () => {
  scrubLegacyTokenStorage()

  const principal = ref<AuthPrincipal | null>(readStoredPrincipal())
  const permissions = computed(() => principal.value?.permissions ?? [])

  let channel: BroadcastChannel | null = null
  let syncBound = false

  function handleRemoteLogout() {
    adminAnalytics.rotate()
    memoryAccessToken = null
    memoryRefreshToken = null
    scrubLegacyTokenStorage()
    writeStoredPrincipal(null)
    principal.value = null
  }

  function onStorageEvent(event: StorageEvent) {
    if (event.key === LOGOUT_SIGNAL_STORAGE_KEY && event.newValue) {
      handleRemoteLogout()
    }
  }

  function bindCrossTabSync() {
    if (syncBound) return
    syncBound = true
    if (typeof BroadcastChannel !== 'undefined') {
      try {
        channel = new BroadcastChannel(SESSION_BROADCAST_CHANNEL)
        channel.onmessage = (event: MessageEvent) => {
          if (event.data && typeof event.data === 'object' && event.data.type === 'logout') {
            handleRemoteLogout()
          }
        }
      } catch {
        channel = null
      }
    }
    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
      window.addEventListener('storage', onStorageEvent)
    }
  }

  function disposeCrossTabSync() {
    if (channel) {
      try {
        channel.close()
      } catch {
        // Ignore close errors
      }
      channel = null
    }
    if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
      window.removeEventListener('storage', onStorageEvent)
    }
    syncBound = false
  }

  function broadcastLogout() {
    const payload = { type: 'logout', ts: Date.now() }
    if (channel) {
      try {
        channel.postMessage(payload)
      } catch {
        // Ignore closed channel errors
      }
    }
    // Non-secret timestamp fallback for cross-tab storage listeners (contains no token secrets).
    const ls = safeStorage('localStorage')
    if (ls) {
      try {
        ls.setItem(LOGOUT_SIGNAL_STORAGE_KEY, String(payload.ts))
      } catch {
        // Ignore storage access errors
      }
    }
  }

  bindCrossTabSync()

  function getAccessToken(): string | null {
    return memoryAccessToken
  }

  function getRefreshToken(): string | null {
    return memoryRefreshToken
  }

  function hasCookieAuth(): boolean {
    return Boolean(readCsrfCookie())
  }

  function save(tokens: TokenPair) {
    scrubLegacyTokenStorage()
    const safePrincipal = sanitizePrincipal(tokens.principal)
    if (readCsrfCookie()) {
      // Same-origin HttpOnly cookies hold access & refresh tokens; avoid keeping tokens in JS memory.
      memoryAccessToken = null
      memoryRefreshToken = null
    } else {
      // Cross-origin local Vite dev fallback: volatile memory only, never persisted to Web Storage.
      memoryAccessToken = tokens.accessToken || null
      memoryRefreshToken = tokens.refreshToken || null
    }
    writeStoredPrincipal(safePrincipal)
    principal.value = safePrincipal
  }

  function clear(options: ClearSessionOptions = {}) {
    const notifyServer = options.notifyServer ?? true
    const broadcast = options.broadcast ?? true

    const prevAccess = memoryAccessToken
    const prevRefresh = memoryRefreshToken
    const csrf = readCsrfCookie()
    adminAnalytics.rotate()
    const hadSession = Boolean(principal.value || prevAccess || prevRefresh || csrf)

    memoryAccessToken = null
    memoryRefreshToken = null
    scrubLegacyTokenStorage()
    writeStoredPrincipal(null)
    principal.value = null

    if (broadcast) {
      broadcastLogout()
    }
    if (notifyServer && hadSession) {
      postRemoteLogout(prevAccess, prevRefresh, csrf)
    }
  }

  async function hydrate(fetchImpl: typeof fetch = fetch): Promise<AuthPrincipal | null> {
    const headers: Record<string, string> = {
      'X-Client-Type': 'WEB', 'X-Analytics-Session-Id': analyticsSessionId()
    }
    if (memoryAccessToken) {
      headers.Authorization = `Bearer ${memoryAccessToken}`
    }
    try {
      const response = await fetchImpl(`${API_BASE_URL}/api/v1/auth/session`, {
        method: 'GET',
        credentials: 'include',
        headers
      })
      if (!response.ok) {
        if (response.status === 401) {
          clear({ notifyServer: false, broadcast: false })
        }
        return null
      }
      const envelope = await response.json()
      if (envelope?.code !== '0') {
        clear({ notifyServer: false, broadcast: false })
        return null
      }
      const safePrincipal = sanitizePrincipal(envelope.data)
      writeStoredPrincipal(safePrincipal)
      principal.value = safePrincipal
      return safePrincipal
    } catch {
      return principal.value
    }
  }

  function analyticsSessionId() {
    return adminAnalytics.id(String(principal.value?.userId ?? ''))
  }

  return {
    principal,
    analyticsSessionId,
    permissions,
    getAccessToken,
    getRefreshToken,
    hasCookieAuth,
    save,
    clear,
    hydrate,
    disposeCrossTabSync
  }
})
