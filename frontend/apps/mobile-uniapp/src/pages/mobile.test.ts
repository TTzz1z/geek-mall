import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'

const apiMock = vi.hoisted(() => ({
  request: vi.fn(),
  isLoggedIn: vi.fn(() => true)
}))

const uniMock = vi.hoisted(() => ({
  getStorageSync: vi.fn((key: string) => (key === 'geek.mobile.accessToken' ? 'mock-token' : '')),
  setStorageSync: vi.fn(),
  removeStorageSync: vi.fn(),
  switchTab: vi.fn(),
  navigateTo: vi.fn(),
  redirectTo: vi.fn(),
  showToast: vi.fn(),
  showModal: vi.fn(),
  pageScrollTo: vi.fn(),
  getSystemInfoSync: vi.fn(() => ({ statusBarHeight: 20 }))
}))

let loadHandler: ((q?: Record<string, string>) => void) | null = null
let showHandler: (() => void) | null = null

vi.mock('@dcloudio/uni-app', () => ({
  onLoad: (cb: (q?: Record<string, string>) => void) => {
    loadHandler = cb
  },
  onShow: (cb: () => void) => {
    showHandler = cb
  }
}))

vi.mock('../api', () => ({
  mobileApi: { request: apiMock.request },
  isLoggedIn: apiMock.isLoggedIn
}))

import { dedupeHomeShowcase } from '../utils/homeFloors'
import IndexPage from './index/index.vue'
import ProductPage from './product/product.vue'
import CheckoutPage from './checkout/checkout.vue'
import PaymentPage from './payment/payment.vue'
import OrdersPage from './orders/orders.vue'
import AiPage from './ai/ai.vue'
import AftersalesPage from './aftersales/aftersales.vue'

function makeShowcaseFixture() {
  const spu10003 = {
    id: 10003,
    title: 'OrionBook Pro 16',
    subtitle: 'GEEK 自营采购 · 高性能创作本',
    minPrice: 8999,
    coverUrl: '/covers/geek-spu-10003.jpg',
    brandName: 'Orion',
    shopType: 'SELF_OPERATED'
  }
  const spu10004 = {
    id: 10004,
    title: 'GEEK SELECT 100W 氮化镓充电器',
    subtitle: '自有品牌 · 三口快充旅行装',
    minPrice: 199,
    coverUrl: '/covers/geek-spu-10004.jpg',
    brandName: 'GEEK SELECT',
    shopType: 'SELF_OPERATED'
  }
  const spu10005 = {
    id: 10005,
    title: 'GEEK SELECT 低延迟机械键盘',
    subtitle: '自有品牌 · 热插拔轴体',
    minPrice: 399,
    coverUrl: '/covers/geek-spu-10005.jpg',
    brandName: 'GEEK SELECT',
    shopType: 'SELF_OPERATED'
  }
  const spu10006 = {
    id: 10006,
    title: 'GEEK SELECT 8 合 1 扩展坞',
    subtitle: '自有品牌 · HDMI 4K / PD 100W',
    minPrice: 329,
    coverUrl: '/covers/geek-spu-10006.jpg',
    brandName: 'GEEK SELECT',
    shopType: 'SELF_OPERATED'
  }
  const spu10010 = {
    id: 10010,
    title: 'Nova Phone Air',
    subtitle: 'GEEK 自营精选 · 轻旗舰',
    minPrice: 3999,
    coverUrl: '/covers/geek-spu-10010.jpg',
    brandName: 'Nova',
    shopType: 'SELF_OPERATED'
  }
  const spu10012 = {
    id: 10012,
    title: 'Nexus Band 7',
    subtitle: 'GEEK 自营 · 运动健康手表',
    minPrice: 1299,
    coverUrl: '/covers/geek-spu-10012.jpg',
    brandName: 'Nexus',
    shopType: 'SELF_OPERATED'
  }
  const spu10013 = {
    id: 10013,
    title: 'GEEK SELECT Buds Lite',
    subtitle: '自有品牌 · 轻量降噪通勤耳机',
    minPrice: 499,
    coverUrl: '/covers/geek-spu-10013.jpg',
    brandName: 'GEEK SELECT',
    shopType: 'SELF_OPERATED'
  }
  const spu10001 = {
    id: 10001,
    title: 'NovaBook Pro 14',
    subtitle: '1.19kg 航空铝机身',
    minPrice: 6999,
    coverUrl: '/covers/geek-spu-10001.jpg',
    brandName: 'Nova',
    shopType: 'OFFICIAL_FLAGSHIP'
  }

  return {
    hero: spu10004,
    floors: [
      {
        code: 'self_operated',
        title: 'GEEK 自营精选',
        subtitle: '平台自营采购的多品牌数码',
        items: [spu10004, spu10005, spu10006, spu10013, spu10010, spu10003, spu10012]
      },
      {
        code: 'geek_select',
        title: 'GEEK SELECT 自有品牌',
        subtitle: '充电、键鼠、扩展坞等配件',
        items: [spu10004, spu10005, spu10006, spu10013]
      },
      {
        code: 'flagship',
        title: '品牌旗舰店',
        subtitle: '官方直营旗舰精选',
        items: [spu10001]
      }
    ]
  }
}

describe('Mobile UniApp Batch 06 UX & Consistency', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    loadHandler = null
    showHandler = null
    apiMock.isLoggedIn.mockReturnValue(true)
    ;(globalThis as unknown as { uni: typeof uniMock }).uni = uniMock
  })

  it('deduplicates first-two-screen home sections (0 SKU overlap between 自营精选 and 自有品牌)', async () => {
    const fixture = makeShowcaseFixture()
    const deduped = dedupeHomeShowcase(fixture)

    expect(deduped.stats.beforeOverlapCount).toBeGreaterThan(0)
    expect(deduped.stats.afterOverlapCount).toBe(0)
    expect(deduped.stats.afterUniqueCount).toBe(deduped.stats.afterTotalCards)

    const selfOp = deduped.floors.find(f => f.code === 'self_operated')
    const geekSelect = deduped.floors.find(f => f.code === 'geek_select')
    expect(selfOp).toBeTruthy()
    expect(geekSelect).toBeTruthy()

    const selfOpIds = new Set(selfOp!.items.map(i => i.id))
    const geekSelectIds = new Set(geekSelect!.items.map(i => i.id))
    for (const id of geekSelectIds) {
      expect(selfOpIds.has(id)).toBe(false)
    }
    if (deduped.hero) {
      expect(selfOpIds.has(deduped.hero.id)).toBe(false)
      expect(geekSelectIds.has(deduped.hero.id)).toBe(false)
    }

    apiMock.request.mockResolvedValueOnce(fixture)
    const wrapper = mount(IndexPage)
    await flushPromises()

    const heroEl = wrapper.find('.hero')
    const selfFloorEl = wrapper.find('[data-floor-code="self_operated"]')
    const geekFloorEl = wrapper.find('[data-floor-code="geek_select"]')

    expect(heroEl.text()).toContain('Nova Phone Air')
    expect(selfFloorEl.text()).toContain('OrionBook Pro 16')
    expect(selfFloorEl.text()).toContain('Nexus Band 7')
    expect(selfFloorEl.text()).not.toContain('Nova Phone Air')
    expect(selfFloorEl.text()).not.toContain('GEEK SELECT 100W 氮化镓充电器')

    expect(geekFloorEl.text()).toContain('GEEK SELECT 100W 氮化镓充电器')
    expect(geekFloorEl.text()).not.toContain('OrionBook Pro 16')
    expect(geekFloorEl.text()).not.toContain('Nova Phone Air')

    // Error + retry recovery
    apiMock.request.mockRejectedValueOnce(new Error('首页接口超时'))
    const errWrapper = mount(IndexPage)
    await flushPromises()
    expect(errWrapper.text()).toContain('首页接口超时')
    expect(errWrapper.text()).toContain('重新加载')
  })

  it('supports SKU switching, sticky CTA bar, and add-to-cart feedback on product page', async () => {
    apiMock.request.mockImplementation((path: string) => {
      if (path === '/api/v1/products/spus/10001') {
        return Promise.resolve({
          id: 10001,
          title: 'NovaBook Pro 14',
          subtitle: '1.19kg 航空铝机身',
          brandName: 'Nova',
          categoryName: '轻薄本',
          minPrice: 6999,
          coverUrl: '/covers/geek-spu-10001.jpg',
          shopId: 3001,
          shopName: 'Nova 官方旗舰店',
          skus: [
            { id: 11001, salePrice: 6999, status: 'ON_SALE', saleAttributes: [{ name: '配置', value: '16G / 512G' }] },
            { id: 11002, salePrice: 7999, status: 'ON_SALE', saleAttributes: [{ name: '配置', value: '32G / 1TB' }] }
          ]
        })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(ProductPage)
    await loadHandler?.({ spuId: '10001' })
    await flushPromises()

    expect(wrapper.find('.sticky-cta-bar').exists()).toBe(true)
    const chips = wrapper.findAll('.sku-chip')
    expect(chips).toHaveLength(2)
    await chips[1].trigger('click')
    expect(wrapper.find('.price').text()).toContain('7,999')

    await wrapper.find('.bar-btn.secondary').trigger('click')
    await flushPromises()
    expect(apiMock.request).toHaveBeenCalledWith(
      '/api/v1/trade/cart/items',
      expect.objectContaining({ method: 'POST', body: { skuId: 11002, quantity: 1 } })
    )
    expect(wrapper.text()).toContain('已将「32G / 1TB」加入购物车')
  })

  it('keeps checkout address readable, enforces requote guard, and avoids sticky footer overlap on input focus', async () => {
    let resolveSecondQuote!: (v: unknown) => void

    apiMock.request.mockImplementation((path: string) => {
      if (path === '/api/v1/user/addresses') {
        return Promise.resolve([
          {
            id: 1,
            receiver: '张三',
            mobile: '13800138000',
            regionCode: '310000',
            regionName: '上海市',
            detail: '浦东新区张江高科园区 88 号',
            isDefault: true
          },
          {
            id: 2,
            receiver: '李四',
            mobile: '13900139000',
            regionCode: '110000',
            regionName: '北京市',
            detail: '海淀区中关村南大街 5 号',
            isDefault: false
          }
        ])
      }
      if (path === '/api/v1/marketing/coupons/mine') {
        return Promise.resolve([{ id: 10, name: '满500减50', discountAmount: 50, status: 'UNUSED' }])
      }
      if (path === '/api/v1/trade/checkout/preview') {
        if (apiMock.request.mock.calls.filter(c => c[0] === '/api/v1/trade/checkout/preview').length === 1) {
          return Promise.resolve({
            checkoutToken: 'ck-token-1',
            payableAmount: 3999,
            totalAmount: 3999,
            discountAmount: 0,
            freightAmount: 0,
            shopGroups: [
              {
                shopId: 3000,
                shopName: 'GEEK 自营',
                items: [{ skuId: 100101, title: 'Nova Phone Air', quantity: 1, payableAmount: 3999 }]
              }
            ]
          })
        }
        return new Promise((resolve) => {
          resolveSecondQuote = resolve
        })
      }
      if (path === '/api/v1/trade/orders') {
        return Promise.resolve({ orderNo: 'GM202612080001' })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(CheckoutPage)
    await loadHandler?.({ mode: 'buyNow', skuId: '100101', quantity: '1' })
    await flushPromises()

    expect(wrapper.text()).toContain('张三 · 13800138000')
    expect(wrapper.text()).toContain('浦东新区张江高科园区 88 号')
    expect(wrapper.find('.footer-submit').classes()).not.toContain('disabled')

    // Soft-keyboard-safe focus handling on points input
    const pointsInput = wrapper.find('.points-input')
    const scrollSpy = vi.fn()
    ;(pointsInput.element as HTMLElement).scrollIntoView = scrollSpy
    await pointsInput.trigger('focus')
    expect(scrollSpy).toHaveBeenCalled()
    expect(wrapper.find('.checkout-footer').classes()).toContain('keyboard-safe-static')

    // Changing address triggers requote & blocks submit until new quote finishes
    await wrapper.find('.card-head .link').trigger('click')
    const addrOptions = wrapper.findAll('.addr-option')
    expect(addrOptions).toHaveLength(2)
    await addrOptions[1].trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('正在生成最新结算快照')
    expect(wrapper.find('.footer-submit').classes()).toContain('disabled')
    await wrapper.find('.footer-submit').trigger('click')
    expect(apiMock.request.mock.calls.filter(c => c[0] === '/api/v1/trade/orders')).toHaveLength(0)

    resolveSecondQuote({
      checkoutToken: 'ck-token-2',
      payableAmount: 3949,
      totalAmount: 3999,
      discountAmount: 50,
      freightAmount: 0,
      shopGroups: [
        {
          shopId: 3000,
          shopName: 'GEEK 自营',
          items: [{ skuId: 100101, title: 'Nova Phone Air', quantity: 1, payableAmount: 3949 }]
        }
      ]
    })
    await flushPromises()

    expect(wrapper.find('.footer-submit').classes()).not.toContain('disabled')
    await wrapper.find('.footer-submit').trigger('click')
    await flushPromises()

    const orderCall = apiMock.request.mock.calls.find(c => c[0] === '/api/v1/trade/orders')
    expect(orderCall).toBeTruthy()
    expect((orderCall![1] as { body: { checkoutToken: string; addressId: number } }).body).toEqual({
      checkoutToken: 'ck-token-2',
      addressId: 2
    })
    expect(uniMock.redirectTo).toHaveBeenCalledWith({
      url: '/pages/payment/payment?orderNo=GM202612080001'
    })
  })

  it('handles payment status lookup and return paths cleanly', async () => {
    apiMock.request.mockResolvedValueOnce({
      orderNo: 'GM202612080002',
      status: 'PAID',
      payableAmount: 199
    })

    const wrapper = mount(PaymentPage)
    await loadHandler?.({ orderNo: 'GM202612080002' })
    await flushPromises()

    expect(wrapper.text()).toContain('已支付')
    expect(wrapper.text()).toContain('查看订单详情')
    expect(wrapper.text()).toContain('返回首页继续逛')
  })

  it('renders mobile AI assistant without PC dead-end redirect and supports /api/v1/ai/conversations prompts', async () => {
    apiMock.request.mockImplementation((path: string) => {
      if (path === '/api/v1/ai/conversations') {
        return Promise.resolve({ conversationNo: 'CONV-M-001' })
      }
      if (path === '/api/v1/ai/conversations/CONV-M-001/messages') {
        return Promise.resolve({
          agent: 'SHOPPING_GUIDE',
          content: '为您推荐 OrionBook Pro 16，适合移动办公与创作。',
          tools: [
            {
              toolName: 'search_products',
              result: {
                data: {
                  items: [
                    { id: 10003, title: 'OrionBook Pro 16', minPrice: 8999, coverUrl: '/covers/geek-spu-10003.jpg' }
                  ]
                }
              }
            }
          ]
        })
      }
      return Promise.resolve({})
    })

    const wrapper = mount(AiPage)
    await flushPromises()

    const text = wrapper.text()
    expect(text).not.toContain('电脑端打开')
    expect(text).not.toContain('完整对话即将开放')
    expect(text).not.toContain('如何体验完整 AI')
    expect(text).toContain('8000元办公本对比')
    expect(text).toContain('查我的订单与物流')

    const chips = wrapper.findAll('.prompt-chip')
    await chips[0].trigger('click')
    await flushPromises()

    expect(apiMock.request).toHaveBeenCalledWith('/api/v1/ai/conversations', expect.objectContaining({ method: 'POST' }))
    expect(apiMock.request).toHaveBeenCalledWith(
      '/api/v1/ai/conversations/CONV-M-001/messages',
      expect.objectContaining({ method: 'POST' })
    )
    expect(wrapper.text()).toContain('OrionBook Pro 16')
    await wrapper.find('.product-mini').trigger('click')
    expect(uniMock.navigateTo).toHaveBeenCalledWith({ url: '/pages/product/product?spuId=10003' })
  })

  it('supports order detail expansion + aftersale query/apply flow', async () => {
    apiMock.request.mockImplementation((path: string) => {
      if (path === '/api/v1/trade/orders') {
        return Promise.resolve([
          { orderNo: 'GM2026120899', status: 'PAID', payableAmount: 398, createdAt: '2026-12-08 12:00:00' }
        ])
      }
      if (path === '/api/v1/trade/orders/GM2026120899') {
        return Promise.resolve({
          orderNo: 'GM2026120899',
          status: 'PAID',
          payableAmount: 398,
          address: { receiver: '张三', mobile: '13800138000', detail: '张江路 88 号' },
          subOrders: [
            {
              subOrderNo: 'SUB-1',
              merchantId: 2000,
              shopName: 'GEEK 自营',
              status: 'PAID',
              items: [{ id: 501, skuId: 14001, title: 'GEEK SELECT 100W 氮化镓充电器', quantity: 2, payableAmount: 398 }]
            }
          ]
        })
      }
      if (path === '/api/v1/aftersales') {
        return Promise.resolve([
          {
            aftersaleNo: 'AS2026120801',
            orderNo: 'GM2026120801',
            type: 'REFUND_ONLY',
            status: 'APPLIED',
            requestedAmount: 199
          }
        ])
      }
      return Promise.resolve({ aftersaleNo: 'AS2026120802' })
    })

    const ordersWrapper = mount(OrdersPage)
    await showHandler?.()
    await flushPromises()
    expect(ordersWrapper.text()).toContain('已支付')
    await ordersWrapper.find('.order-head').trigger('click')
    await flushPromises()
    expect(ordersWrapper.text()).toContain('申请售后')
    await ordersWrapper.find('.aftersale-btn').trigger('click')
    expect(uniMock.navigateTo).toHaveBeenCalledWith({
      url: expect.stringContaining('/pages/aftersales/aftersales?apply=1&orderNo=GM2026120899')
    })

    const wrapper = mount(AftersalesPage)
    await loadHandler?.({
      apply: '1',
      orderNo: 'GM2026120899',
      orderItemId: '501',
      merchantId: '2000',
      maxQty: '2',
      maxAmount: '398',
      title: 'GEEK SELECT 100W 氮化镓充电器'
    })
    await showHandler?.()
    await flushPromises()

    expect(wrapper.text()).toContain('已申请（待审核）')
    expect(wrapper.text()).toContain('仅退款')
    expect(wrapper.text()).toContain('发起售后申请')

    await wrapper.find('.apply-form .btn-primary').trigger('click')
    await flushPromises()
    expect(apiMock.request).toHaveBeenCalledWith(
      '/api/v1/aftersales',
      expect.objectContaining({
        method: 'POST',
        body: expect.objectContaining({
          orderNo: 'GM2026120899',
          orderItemId: 501,
          merchantId: 2000,
          type: 'REFUND_ONLY',
          quantity: 2,
          amount: 398
        })
      })
    )
  })
})
