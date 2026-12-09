import { ApiClient } from '@geek-mall/api-client'
import type { TokenPair } from '@geek-mall/api-types'
import { createAnalyticsSession, type CheckoutAttribution } from '@geek-mall/shared-utils'

export const mallApiBase = import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080'
const identityKey = 'geek.analytics.mall-identity'
const analytics = createAnalyticsSession('mall')
const identity = () => localStorage.getItem('geek.accessToken') ? localStorage.getItem(identityKey) || 'existing-user' : ''
export const analyticsSessionId = () => analytics.id(identity())
export const checkoutAttribution = () => analytics.attribution(identity())
export const recordAttribution = (sessionId: string, proof: CheckoutAttribution) =>
  analytics.record(identity(), sessionId, proof)

export const tokenStore = {
  getAccessToken: () => localStorage.getItem('geek.accessToken'),
  getRefreshToken: () => localStorage.getItem('geek.refreshToken'),
  setTokens: (tokens: TokenPair) => {
    if (tokens.principal?.userId != null) localStorage.setItem(identityKey, String(tokens.principal.userId))
    localStorage.setItem('geek.accessToken', tokens.accessToken)
    localStorage.setItem('geek.refreshToken', tokens.refreshToken)
    analyticsSessionId()
  },
  clear: () => {
    localStorage.removeItem('geek.accessToken')
    localStorage.removeItem('geek.refreshToken')
    localStorage.removeItem(identityKey)
    analytics.rotate()
  }
}

export const mallApi = new ApiClient(mallApiBase, tokenStore, analyticsSessionId)
