import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createAnalyticsSession } from '@geek-mall/shared-utils'
import { analyticsSessionId, recordAttribution, tokenStore } from './api'
import { tradeApi } from './api/trade'

const uuid4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

describe('analytics session attribution', () => {
  beforeEach(() => {
    sessionStorage.clear()
    const storage = new Map<string, string>()
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => storage.get(key) ?? null,
      setItem: (key: string, value: string) => storage.set(key, value),
      removeItem: (key: string) => storage.delete(key)
    })
  })
  afterEach(() => {
    tokenStore.clear()
    vi.unstubAllGlobals()
  })

  it('keeps verified references through reload and discards in-flight proofs on identity changes', () => {
    const tab = createAnalyticsSession('mall-test')
    const guest = tab.id('')
    expect(guest).toMatch(uuid4)
    tab.record('', guest, { exposureId: 'guest-1' })
    const buyer = tab.id('42')
    expect(buyer).toMatch(uuid4)
    expect(buyer).not.toBe(guest)
    expect(tab.attribution('42')).toEqual({})
    tab.record('42', guest, { exposureId: 'late-guest' })
    expect(tab.attribution('42')).toEqual({})
    tab.record('42', buyer, { aiTurnId: 'turn-1' })
    tab.record('42', buyer, { exposureId: 'exposure-2' })
    const restored = createAnalyticsSession('mall-test')
    expect(restored.id('42')).toBe(buyer)
    expect(restored.attribution('42')).toEqual({ aiTurnId: 'turn-1', exposureId: 'exposure-2' })
    expect(restored.rotate()).not.toBe(guest)
    expect(restored.attribution('')).toEqual({})
  })

  it('puts both server-issued references and the same tab session on checkout preview', async () => {
    localStorage.setItem('geek.accessToken', 'buyer-fixture')
    const session = analyticsSessionId()
    recordAttribution(session, { aiTurnId: 'turn-1', exposureId: 'exposure-2' })
    const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: '0', data: {} })))
    vi.stubGlobal('fetch', fetch)

    await tradeApi.preview({ source: 'BUY_NOW', directItem: { skuId: 5, quantity: 1 }, addressId: 10, deliveryMethod: 'EXPRESS' })

    const [, request] = fetch.mock.calls[0]
    expect(request.headers.get('X-Analytics-Session-Id')).toBe(session)
    expect(JSON.parse(request.body).attribution).toEqual({ aiTurnId: 'turn-1', exposureId: 'exposure-2' })
  })
})
