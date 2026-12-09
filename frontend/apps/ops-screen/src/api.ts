import { ApiClient } from '@geek-mall/api-client'
import type { TokenPair } from '@geek-mall/api-types'

import { createAnalyticsSession } from '@geek-mall/shared-utils'

const analytics = createAnalyticsSession('wallboard')
const identityKey = 'geek.analytics.wallboard-identity'
const analyticsSessionId = () => analytics.id(localStorage.getItem(identityKey) || '')
export const opsAuth = {
  getAccessToken: () => localStorage.getItem('geek.ops.accessToken'),
  getRefreshToken: () => localStorage.getItem('geek.ops.refreshToken'),
  setTokens: (tokens: TokenPair) => {
    if (tokens.principal?.userId != null) localStorage.setItem(identityKey, String(tokens.principal.userId))
    localStorage.setItem('geek.ops.accessToken', tokens.accessToken)
    localStorage.setItem('geek.ops.refreshToken', tokens.refreshToken)
  },
  clear: () => {
    localStorage.removeItem('geek.ops.accessToken')
    localStorage.removeItem('geek.ops.refreshToken')
    localStorage.removeItem(identityKey)
    analytics.rotate()
  }
}

export const opsApi = new ApiClient(import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080', opsAuth, analyticsSessionId)
