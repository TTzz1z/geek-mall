import type { ApiResponse, TokenPair } from '@geek-mall/api-types'
import { readCsrfCookie, useSessionStore } from './session'

const MUTATING_METHODS = new Set(['POST', 'PUT', 'PATCH', 'DELETE'])

function isMutatingMethod(method?: string): boolean {
  return Boolean(method && MUTATING_METHODS.has(method.toUpperCase()))
}

function nextRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `req-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

export class AdminApiClient {
  private refreshPromise: Promise<TokenPair> | null = null

  constructor(
    private readonly baseUrl: string,
    private readonly fetchImpl: typeof fetch = (...args) => fetch(...args)
  ) {}

  async request<T>(path: string, init: RequestInit = {}, retry = true): Promise<T> {
    const session = useSessionStore()
    const headers = new Headers(init.headers)
    if (!(init.body instanceof FormData) && !headers.has('Content-Type')) {
      headers.set('Content-Type', 'application/json')
    }
    headers.set('X-Request-Id', nextRequestId())
    headers.set('X-Client-Type', 'WEB')

    const accessToken = session.getAccessToken()
    if (accessToken) {
      headers.set('Authorization', `Bearer ${accessToken}`)
    } else if (isMutatingMethod(init.method)) {
      const csrf = readCsrfCookie()
      if (csrf) {
        headers.set('X-CSRF-Token', csrf)
      }
    }

    const response = await this.fetchImpl(`${this.baseUrl}${path}`, {
      ...init,
      credentials: 'include',
      headers
    })

    if (response.status === 401 && retry && (session.getRefreshToken() || readCsrfCookie())) {
      await this.refreshOnce()
      return this.request<T>(path, init, false)
    }

    const envelope = (await response.json()) as ApiResponse<T>
    if (!response.ok || envelope.code !== '0') {
      throw new Error(envelope.message || `请求失败 (${response.status})`)
    }
    return envelope.data
  }

  private refreshOnce(): Promise<TokenPair> {
    if (!this.refreshPromise) {
      const session = useSessionStore()
      const refreshToken = session.getRefreshToken()
      const csrf = readCsrfCookie()
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
        'X-Request-Id': nextRequestId(),
        'X-Client-Type': 'WEB'
      }
      if (!refreshToken && csrf) {
        headers['X-CSRF-Token'] = csrf
      }
      const body = refreshToken ? JSON.stringify({ refreshToken }) : '{}'

      this.refreshPromise = this.fetchImpl(`${this.baseUrl}/api/v1/auth/refresh`, {
        method: 'POST',
        credentials: 'include',
        headers,
        body
      })
        .then(async response => {
          const envelope = (await response.json()) as ApiResponse<TokenPair>
          if (!response.ok || envelope.code !== '0') {
            throw new Error(envelope.message || '会话已过期，请重新登录')
          }
          session.save(envelope.data)
          return envelope.data
        })
        .catch(error => {
          session.clear({ notifyServer: false, broadcast: true })
          throw error
        })
        .finally(() => {
          this.refreshPromise = null
        })
    }
    return this.refreshPromise
  }
}

export function createAdminApi(baseUrl = import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080', fetchImpl?: typeof fetch) {
  return new AdminApiClient(baseUrl, fetchImpl)
}

export const adminApi = createAdminApi()
