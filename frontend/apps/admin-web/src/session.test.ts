import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AuthPrincipal, TokenPair } from '@geek-mall/api-types'
import {
  CSRF_COOKIE_NAME,
  LEGACY_ACCESS_TOKEN_KEY,
  LEGACY_REFRESH_TOKEN_KEY,
  LOGOUT_SIGNAL_STORAGE_KEY,
  PRINCIPAL_STORAGE_KEY,
  SESSION_BROADCAST_CHANNEL,
  readCsrfCookie,
  useSessionStore
} from './session'
import { createAdminApi } from './api'

const samplePrincipal: AuthPrincipal = {
  userId: 1,
  username: 'admin',
  audience: 'BACKOFFICE',
  merchantId: null,
  shopId: null,
  roles: ['SYSTEM_ADMIN'],
  permissions: ['*']
}

const sampleTokens: TokenPair = {
  accessToken: 'eyJ.secret.access-token-1',
  refreshToken: 'secret-refresh-token-1',
  expiresIn: 900,
  principal: samplePrincipal
}

function createMemoryStorage(): Storage {
  const map = new Map<string, string>()
  return {
    get length() {
      return map.size
    },
    clear() {
      map.clear()
    },
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null
    },
    key(index: number) {
      return Array.from(map.keys())[index] ?? null
    },
    removeItem(key: string) {
      map.delete(key)
    },
    setItem(key: string, value: string) {
      map.set(key, String(value))
    }
  }
}

let mockLocalStorage: Storage
let mockSessionStorage: Storage

function clearCookies() {
  document.cookie = `${CSRF_COOKIE_NAME}=; path=/; max-age=0`
}

describe('admin-web session security & CSRF client', () => {
  beforeEach(() => {
    mockLocalStorage = createMemoryStorage()
    mockSessionStorage = createMemoryStorage()
    vi.stubGlobal('localStorage', mockLocalStorage)
    vi.stubGlobal('sessionStorage', mockSessionStorage)
    Object.defineProperty(window, 'localStorage', { value: mockLocalStorage, configurable: true })
    Object.defineProperty(window, 'sessionStorage', { value: mockSessionStorage, configurable: true })
    setActivePinia(createPinia())
    clearCookies()
  })

  afterEach(() => {
    const store = useSessionStore()
    store.clear({ notifyServer: false, broadcast: false })
    store.disposeCrossTabSync()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
    clearCookies()
  })

  it('never persists accessToken or refreshToken to localStorage or sessionStorage and scrubs legacy keys', () => {
    localStorage.setItem(LEGACY_ACCESS_TOKEN_KEY, 'legacy-access-secret')
    localStorage.setItem(LEGACY_REFRESH_TOKEN_KEY, 'legacy-refresh-secret')
    document.cookie = `${CSRF_COOKIE_NAME}=csrf-cookie-token-1234567890; path=/`

    const store = useSessionStore()
    expect(localStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()

    store.save(sampleTokens)

    expect(localStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()
    expect(sessionStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(sessionStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()

    // Non-secret principal is kept for UI routing, with zero token material.
    const storedPrincipalRaw = localStorage.getItem(PRINCIPAL_STORAGE_KEY) || ''
    expect(storedPrincipalRaw).toContain('"username":"admin"')
    expect(storedPrincipalRaw).not.toContain(sampleTokens.accessToken)
    expect(storedPrincipalRaw).not.toContain(sampleTokens.refreshToken)

    // In same-origin cookie mode, tokens are not even retained in JS memory.
    expect(store.hasCookieAuth()).toBe(true)
    expect(store.getAccessToken()).toBeNull()
    expect(store.getRefreshToken()).toBeNull()
  })

  it('keeps cross-origin dev fallback tokens strictly in memory without touching Web Storage', () => {
    const store = useSessionStore()
    expect(readCsrfCookie()).toBeNull()

    store.save(sampleTokens)

    expect(localStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()
    expect(sessionStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(sessionStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()
    expect(store.getAccessToken()).toBe(sampleTokens.accessToken)
    expect(store.getRefreshToken()).toBe(sampleTokens.refreshToken)
  })

  it('sends credentials:include and X-CSRF-Token on cookie-based mutations and refreshes via rotated cookie', async () => {
    document.cookie = `${CSRF_COOKIE_NAME}=csrf-initial-token-1234567890; path=/`
    const store = useSessionStore()
    store.save(sampleTokens)

    const fetchMock = vi.fn()
      // 1st POST returns 401 (expired access cookie)
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ code: 'AU40101', message: 'expired', data: null }), {
          status: 401,
          headers: { 'Content-Type': 'application/json' }
        })
      )
      // 2nd call: cookie-based refresh with CSRF header succeeds and rotates CSRF cookie
      .mockImplementationOnce(async () => {
        document.cookie = `${CSRF_COOKIE_NAME}=csrf-rotated-token-abcdef123456; path=/`
        return new Response(
          JSON.stringify({
            code: '0',
            message: 'ok',
            data: {
              ...sampleTokens,
              accessToken: 'eyJ.rotated.access',
              refreshToken: 'rotated-refresh'
            }
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      })
      // 3rd call: retried original mutation succeeds with rotated CSRF header
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ code: '0', message: 'ok', data: { ok: true } }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' }
        })
      )

    const api = createAdminApi('', fetchMock as unknown as typeof fetch)
    const result = await api.request<{ ok: boolean }>('/api/v1/admin/users/4/status?status=DISABLED', {
      method: 'POST'
    })

    expect(result).toEqual({ ok: true })
    expect(fetchMock).toHaveBeenCalledTimes(3)

    const firstInit = fetchMock.mock.calls[0][1] as RequestInit
    expect(firstInit.credentials).toBe('include')
    const firstHeaders = new Headers(firstInit.headers)
    expect(firstHeaders.get('Authorization')).toBeNull()
    expect(firstHeaders.get('X-CSRF-Token')).toBe('csrf-initial-token-1234567890')

    const refreshUrl = fetchMock.mock.calls[1][0]
    const refreshInit = fetchMock.mock.calls[1][1] as RequestInit
    expect(refreshUrl).toBe('/api/v1/auth/refresh')
    expect(refreshInit.credentials).toBe('include')
    expect(refreshInit.body).toBe('{}')
    expect(new Headers(refreshInit.headers).get('X-CSRF-Token')).toBe('csrf-initial-token-1234567890')

    const retryHeaders = new Headers((fetchMock.mock.calls[2][1] as RequestInit).headers)
    expect(retryHeaders.get('X-CSRF-Token')).toBe('csrf-rotated-token-abcdef123456')

    // Still zero tokens persisted in localStorage after refresh rotation.
    expect(localStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()
  })

  it('broadcasts multi-tab logout via BroadcastChannel and non-secret storage event and revokes server session', async () => {
    const postedMessages: Array<{ channel: string; payload: unknown }> = []
    const listeners: Array<(event: MessageEvent) => void> = []

    class MockBroadcastChannel {
      name: string
      onmessage: ((event: MessageEvent) => void) | null = null
      constructor(name: string) {
        this.name = name
        listeners.push(ev => this.onmessage?.(ev))
      }
      postMessage(payload: unknown) {
        postedMessages.push({ channel: this.name, payload })
      }
      close() {}
    }

    vi.stubGlobal('BroadcastChannel', MockBroadcastChannel)
    const fetchSpy = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ code: '0', message: 'ok', data: null }), { status: 200 })
    )
    vi.stubGlobal('fetch', fetchSpy)

    document.cookie = `${CSRF_COOKIE_NAME}=csrf-logout-token-1234567890; path=/`
    const store = useSessionStore()
    store.save(sampleTokens)
    expect(store.principal?.username).toBe('admin')

    store.clear()

    expect(store.principal).toBeNull()
    expect(localStorage.getItem(PRINCIPAL_STORAGE_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_ACCESS_TOKEN_KEY)).toBeNull()
    expect(localStorage.getItem(LEGACY_REFRESH_TOKEN_KEY)).toBeNull()

    // BroadcastChannel message holds only type + timestamp, zero token secrets.
    expect(postedMessages).toHaveLength(1)
    expect(postedMessages[0].channel).toBe(SESSION_BROADCAST_CHANNEL)
    expect(JSON.stringify(postedMessages[0].payload)).not.toContain(sampleTokens.accessToken)
    expect(JSON.stringify(postedMessages[0].payload)).not.toContain(sampleTokens.refreshToken)
    expect((postedMessages[0].payload as { type: string }).type).toBe('logout')

    // Storage signal holds timestamp only, zero token secrets.
    const signal = localStorage.getItem(LOGOUT_SIGNAL_STORAGE_KEY)
    expect(signal).toMatch(/^\d+$/)

    // Remote server revocation was fired with credentials: include + CSRF header.
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(String(fetchSpy.mock.calls[0][0])).toContain('/api/v1/auth/logout')
    const logoutInit = fetchSpy.mock.calls[0][1] as RequestInit
    expect(logoutInit.credentials).toBe('include')
    expect(new Headers(logoutInit.headers).get('X-CSRF-Token')).toBe('csrf-logout-token-1234567890')

    // Simulate another tab receiving a storage logout event without re-calling server logout.
    store.save(sampleTokens)
    expect(store.principal?.username).toBe('admin')
    window.dispatchEvent(
      new StorageEvent('storage', { key: LOGOUT_SIGNAL_STORAGE_KEY, newValue: String(Date.now() + 10) })
    )
    expect(store.principal).toBeNull()
    expect(fetchSpy).toHaveBeenCalledTimes(1)

    // Simulate another tab receiving BroadcastChannel logout message.
    store.save(sampleTokens)
    expect(store.principal?.username).toBe('admin')
    for (const listener of listeners) {
      listener(new MessageEvent('message', { data: { type: 'logout', ts: Date.now() + 20 } }))
    }
    expect(store.principal).toBeNull()
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })
})
