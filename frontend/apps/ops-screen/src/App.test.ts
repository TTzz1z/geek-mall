import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from './App.vue'

const mockChart = {
  setOption: vi.fn(),
  resize: vi.fn(),
  dispose: vi.fn()
}

vi.mock('echarts', () => ({
  init: vi.fn(() => mockChart),
  graphic: {
    LinearGradient: vi.fn()
  }
}))

const mockRequest = vi.fn()
vi.mock('./api', () => ({
  opsApi: {
    request: (...args: unknown[]) => mockRequest(...args)
  }
}))

describe('ops-screen App.vue', () => {
  const store = new Map<string, string>()
  const memoryStorage = {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => { store.set(k, String(v)) },
    removeItem: (k: string) => { store.delete(k) },
    clear: () => { store.clear() },
    key: (i: number) => Array.from(store.keys())[i] ?? null,
    get length() { return store.size }
  }

  beforeEach(() => {
    vi.stubGlobal('localStorage', memoryStorage)
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-08T10:00:00+08:00'))
    localStorage.clear()
    localStorage.setItem('geek.ops.accessToken', 'ops-test-token')
    mockRequest.mockReset()
    mockChart.setOption.mockReset()
    mockChart.resize.mockReset()
    mockChart.dispose.mockReset()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('labels PAID_USERS accurately as 支付用户数（去重） with unit, window, and LIVE/SEED source tags', async () => {
    mockRequest.mockImplementation((url: string) => {
      if (url.startsWith('/api/v1/admin/analytics/dashboard')) {
        return Promise.resolve({
          overview: {
            GMV: 200,
            ORDER_COUNT: 1,
            PAID_USERS: 1,
            SETTLEMENT_LINE_COUNT: 2,
            REFUND_AMOUNT: 0,
            PAYABLE_AMOUNT: 190
          },
          categories: [{ dimension: 'PHONE', value: 200 }],
          metricDate: '2026-12-08',
          timezone: 'Asia/Shanghai',
          dataSource: 'LIVE',
          carryForward: false,
          seedExcluded: true,
          referenceDate: '2026-12-07',
          referenceOverview: { ORDER_COUNT: 7, PAID_USERS: 5, GMV: 700 },
          updatedAt: '2026-12-08T10:00:00+08:00'
        })
      }
      if (url.startsWith('/api/v1/admin/analytics/metrics')) {
        return Promise.resolve([
          { metricDate: '2026-12-07', metricCode: 'ORDER_COUNT', dimension: 'ALL', metricValue: 7 },
          { metricDate: '2026-12-07', metricCode: 'PAID_USERS', dimension: 'ALL', metricValue: 5 },
          { metricDate: '2026-12-07', metricCode: 'GMV', dimension: 'ALL', metricValue: 700 },
          { metricDate: '2026-12-08', metricCode: 'GMV', dimension: 'ALL', metricValue: 200 }
        ])
      }
      if (url.startsWith('/api/v1/admin/inventory/low-stock-summary')) {
        return Promise.resolve({ lowStockSkuCount: 3 })
      }
      if (url.startsWith('/api/v1/admin/service/sla-breach-summary')) {
        return Promise.resolve({ slaBreachCount: 1 })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(App)
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('支付用户数（去重）')
    expect(text).not.toContain('当前活跃用户')
    expect(text).toContain('Asia/Shanghai')
    expect(text).toContain('LIVE')
    expect(text).toContain('当日')
    expect(text).toContain('元')
    expect(text).toContain('单')
    expect(text).toContain('人')
    expect(text).toContain('2026-12-07')
    wrapper.unmount()
  })

  it('distinguishes empty LIVE runtime day from SEED demo baseline', async () => {
    mockRequest.mockImplementation((url: string) => {
      if (url.startsWith('/api/v1/admin/analytics/dashboard')) {
        return Promise.resolve({
          overview: {
            GMV: 0,
            ORDER_COUNT: 0,
            PAID_USERS: 0,
            SETTLEMENT_LINE_COUNT: 0,
            REFUND_AMOUNT: 0,
            PAYABLE_AMOUNT: 0
          },
          categories: [],
          metricDate: '2026-12-08',
          timezone: 'Asia/Shanghai',
          dataSource: 'EMPTY',
          carryForward: false,
          seedExcluded: true,
          referenceDate: '2026-12-07',
          referenceOverview: { ORDER_COUNT: 7 },
          updatedAt: '2026-12-08T10:00:00+08:00'
        })
      }
      if (url.startsWith('/api/v1/admin/analytics/metrics')) {
        return Promise.resolve([])
      }
      if (url.startsWith('/api/v1/admin/inventory/low-stock-summary')) {
        return Promise.resolve({ lowStockSkuCount: 0 })
      }
      if (url.startsWith('/api/v1/admin/service/sla-breach-summary')) {
        return Promise.resolve({ slaBreachCount: 0 })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(App)
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('今日暂无实时成交')
    expect(text).toContain('已隔离 SEED 演示数据')
    expect(text).not.toContain('8,492')
    expect(text).not.toContain('26,104')
    wrapper.unmount()
  })

  it('keeps CS SLA refreshing when inventory risk API fails, shows 未知/依赖中断 + last-success time, and recovers cleanly', async () => {
    let stockShouldFail = false
    let stockVal = 4
    let slaVal = 2

    mockRequest.mockImplementation((url: string) => {
      if (url.startsWith('/api/v1/admin/analytics/dashboard')) {
        return Promise.resolve({
          overview: { GMV: 500, ORDER_COUNT: 2, PAID_USERS: 2, SETTLEMENT_LINE_COUNT: 3, REFUND_AMOUNT: 20 },
          categories: [{ dimension: 'PHONE', value: 500 }],
          metricDate: '2026-12-08',
          timezone: 'Asia/Shanghai',
          dataSource: 'LIVE',
          carryForward: false,
          updatedAt: '2026-12-08T10:00:00+08:00'
        })
      }
      if (url.startsWith('/api/v1/admin/analytics/metrics')) {
        return Promise.resolve([])
      }
      if (url.startsWith('/api/v1/admin/inventory/low-stock-summary')) {
        if (stockShouldFail) return Promise.reject(new Error('503 inventory timeout'))
        return Promise.resolve({ lowStockSkuCount: stockVal })
      }
      if (url.startsWith('/api/v1/admin/service/sla-breach-summary')) {
        return Promise.resolve({ slaBreachCount: slaVal })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(App)
    await flushPromises()

    const stockItem = () => wrapper.find('[data-risk-key="stock"]')
    const slaItem = () => wrapper.find('[data-risk-key="sla"]')

    expect(stockItem().exists()).toBe(true)
    expect(stockItem().text()).toContain('4')
    expect(slaItem().text()).toContain('2')
    expect(stockItem().text()).toContain('10:00:00')

    // Poll 2: inventory risk fails, CS SLA succeeds with updated count 5
    stockShouldFail = true
    slaVal = 5
    await vi.advanceTimersByTimeAsync(10_000)
    await flushPromises()

    expect(slaItem().text()).toContain('5')
    expect(slaItem().text()).not.toContain('依赖中断')
    expect(stockItem().text()).toContain('未知')
    expect(stockItem().text()).toContain('依赖中断')
    expect(stockItem().text()).toContain('10:00:00') // last-success timestamp preserved
    expect(stockItem().find('strong').text()).not.toBe('0')

    // Poll 3: inventory risk recovers with count 1
    stockShouldFail = false
    stockVal = 1
    slaVal = 3
    await vi.advanceTimersByTimeAsync(10_000)
    await flushPromises()

    expect(stockItem().text()).toContain('1')
    expect(stockItem().text()).not.toContain('依赖中断')
    expect(stockItem().text()).toContain('10:00:20')
    expect(slaItem().text()).toContain('3')
    wrapper.unmount()
  })

  it('renders symbol+text freshness and anomaly cues (never color-only) and accessible login labels', async () => {
    mockRequest.mockImplementation((url: string) => {
      if (url.startsWith('/api/v1/admin/analytics/dashboard')) {
        return Promise.resolve({
          overview: { GMV: 1000, ORDER_COUNT: 4, PAID_USERS: 3, SETTLEMENT_LINE_COUNT: 5, REFUND_AMOUNT: 0 },
          categories: [{ dimension: 'PHONE', value: 1000 }],
          metricDate: '2026-12-08',
          timezone: 'Asia/Shanghai',
          dataSource: 'SEED',
          updatedAt: '2026-12-08T10:00:00+08:00'
        })
      }
      if (url.startsWith('/api/v1/admin/analytics/metrics')) return Promise.resolve([])
      if (url.startsWith('/api/v1/admin/inventory/low-stock-summary')) return Promise.resolve({ lowStockSkuCount: 2 })
      if (url.startsWith('/api/v1/admin/service/sla-breach-summary')) return Promise.resolve({ slaBreachCount: 0 })
      return Promise.resolve({})
    })

    const wrapper = mount(App)
    await flushPromises()

    const freshness = wrapper.find('[data-testid="freshness-badge"]')
    expect(freshness.exists()).toBe(true)
    expect(freshness.text()).toContain('SEED')
    expect(freshness.text()).toContain('演示基线')
    expect(wrapper.find('[data-risk-key="stock"] .risk-cue-badge').text()).toContain('库存预警')
    expect(wrapper.find('[data-risk-key="sla"] .risk-cue-badge').text()).toContain('正常')
    wrapper.unmount()

    localStorage.removeItem('geek.ops.accessToken')
    const loginWrapper = mount(App)
    await flushPromises()
    expect(loginWrapper.find('label[for="ops-login-user"]').exists()).toBe(true)
    expect(loginWrapper.find('label[for="ops-login-pass"]').exists()).toBe(true)
    loginWrapper.unmount()
  })
})
