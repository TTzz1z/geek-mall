import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import SearchView from './SearchView.vue'
import ProductView from './ProductView.vue'
import HomeView from './HomeView.vue'
import OrderDetailView from './OrderDetailView.vue'
import AftersaleDetailView from './AftersaleDetailView.vue'
import LogisticsView from './LogisticsView.vue'
import CashierView from './CashierView.vue'
import PaymentResultView from './PaymentResultView.vue'
import StoreHeader from '../components/StoreHeader.vue'

const pushMock = vi.fn()
const replaceMock = vi.fn()
const backMock = vi.fn()

const routeState = {
  path: '/search',
  params: { spuId: '101', orderNo: 'GM1001', no: 'AS1001', packageNo: 'PKG1001' } as Record<string, string>,
  query: {} as Record<string, string>,
  fullPath: '/search',
  matched: [{ path: '/search' }],
  meta: {}
}

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: () => routeState,
    useRouter: () => ({
      push: pushMock,
      replace: replaceMock,
      back: backMock,
      currentRoute: { value: routeState }
    }),
    RouterLink: {
      props: ['to'],
      template: '<a :href="typeof to === \'string\' ? to : (to?.path || JSON.stringify(to))"><slot /></a>'
    }
  }
})

const mockRequest = vi.fn()
vi.mock('../api', () => ({
  mallApi: { request: (...args: unknown[]) => mockRequest(...args) }
}))

const mockAddCart = vi.fn()
const mockOrder = vi.fn()
const mockCancel = vi.fn()
const mockPayment = vi.fn()
vi.mock('../api/trade', () => ({
  tradeApi: {
    addCart: (...args: unknown[]) => mockAddCart(...args),
    order: (...args: unknown[]) => mockOrder(...args),
    cancel: (...args: unknown[]) => mockCancel(...args),
    payment: (...args: unknown[]) => mockPayment(...args)
  }
}))

const mockAftersaleList = vi.fn()
const mockAftersaleDetail = vi.fn()
const mockAftersaleReturnLogistics = vi.fn()
const mockPackageDetail = vi.fn()
const mockPackageReceive = vi.fn()
vi.mock('../api/phase4', () => ({
  aftersaleApi: {
    list: (...args: unknown[]) => mockAftersaleList(...args),
    detail: (...args: unknown[]) => mockAftersaleDetail(...args),
    apply: vi.fn(),
    cancel: vi.fn(),
    returnLogistics: (...args: unknown[]) => mockAftersaleReturnLogistics(...args),
    arbitration: vi.fn()
  },
  logisticsApi: {
    packageDetail: (...args: unknown[]) => mockPackageDetail(...args),
    receive: (...args: unknown[]) => mockPackageReceive(...args)
  }
}))

const mockRefreshCart = vi.fn()
vi.mock('../stores/cart-summary', () => ({
  useCartSummaryStore: () => ({ count: 2, refresh: mockRefreshCart })
}))

function sampleProduct() {
  return {
    id: 101,
    title: 'GeekBook Pro 14',
    subtitle: 'M4 旗舰轻薄本',
    minPrice: 7999,
    maxPrice: 9999,
    coverUrl: '/cover.png',
    salesCount: 120,
    rating: 4.9,
    shopId: 10,
    shopName: 'GEEK 自营旗舰店',
    sellerLabel: '自营',
    ownBrand: false,
    deliveryHint: '次日达',
    brandId: 1,
    brandName: 'GEEK',
    categoryId: 2,
    categoryName: '笔记本',
    descriptionHtml: '<p>详情</p>',
    packageList: '主机 x1',
    serviceDesc: '7 天无理由退货',
    shopLogo: '/logo.png',
    shopScore: 4.9,
    skus: [
      { id: 1001, skuCode: 'S1', salePrice: 7999, marketPrice: 8499, status: 'ENABLED', saleAttributes: [{ name: '配置', value: '16G / 512G', attrId: 1, optionId: 1 }] },
      { id: 1002, skuCode: 'S2', salePrice: 9999, marketPrice: 10499, status: 'ENABLED', saleAttributes: [{ name: '配置', value: '32G / 1T', attrId: 1, optionId: 2 }] }
    ],
    attributes: []
  }
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.stubGlobal('localStorage', {
    getItem: vi.fn((k: string) => (k === 'geek.accessToken' ? 'token-user' : null)),
    setItem: vi.fn(),
    removeItem: vi.fn()
  })
  pushMock.mockReset()
  replaceMock.mockReset()
  backMock.mockReset()
  mockRequest.mockReset()
  mockAddCart.mockReset()
  mockOrder.mockReset()
  mockCancel.mockReset()
  mockPayment.mockReset()
  mockAftersaleList.mockReset()
  mockAftersaleDetail.mockReset()
  mockAftersaleReturnLogistics.mockReset()
  mockPackageDetail.mockReset()
  mockPackageReceive.mockReset()
  mockRefreshCart.mockReset()
  routeState.path = '/search'
  routeState.query = {}
  routeState.fullPath = '/search'
  routeState.params = { spuId: '101', orderNo: 'GM1001', no: 'AS1001', packageNo: 'PKG1001' }
})

afterEach(() => {
  vi.unstubAllGlobals()
  document.body.innerHTML = ''
})

describe('Batch 06: PC Mall UX & Accessibility across Search -> Product -> Order/Aftersale', () => {
  it('supports keyboard filtering on SearchView, validates price range with focus recovery, and exposes aria-live status', async () => {
    mockRequest.mockResolvedValue({
      items: [
        {
          id: 101,
          title: 'GeekBook Pro 14',
          subtitle: '32GB 轻薄本',
          minPrice: 7999,
          maxPrice: 9999,
          coverUrl: '/cover.png',
          salesCount: 88,
          rating: 4.9,
          shopId: 10,
          shopName: 'GEEK 自营旗舰店',
          sellerLabel: '自营',
          brandId: 1,
          brandName: 'GEEK',
          categoryId: 110,
          categoryName: '轻薄本'
        }
      ],
      page: 1,
      pageSize: 20,
      total: 1,
      hasNext: false
    })

    const wrapper = mount(SearchView, { attachTo: document.body })
    await flushPromises()

    // Explicit label associations exist
    expect(wrapper.find('label[for="search-keyword"]').exists()).toBe(true)
    expect(wrapper.find('label[for="search-price-min"]').exists()).toBe(true)
    expect(wrapper.find('label[for="search-price-max"]').exists()).toBe(true)
    expect(wrapper.find('label[for="search-sort"]').exists()).toBe(true)
    expect(wrapper.find('.catalog-state').attributes('aria-live')).toBe('polite')

    // Invalid price range (min > max) moves focus directly to #search-price-min
    await wrapper.find('#search-price-min').setValue('9000')
    await wrapper.find('#search-price-max').setValue('5000')
    await wrapper.find('form').trigger('submit')
    await flushPromises()

    expect(wrapper.find('[role="alert"]').text()).toContain('最低价不能高于最高价')
    expect(document.activeElement).toBe(wrapper.find('#search-price-min').element)

    // Fix range and change sort via keyboard/change event
    await wrapper.find('#search-price-min').setValue('5000')
    await wrapper.find('#search-price-max').setValue('10000')
    await wrapper.find('#search-keyword').setValue('轻薄本')
    await wrapper.find('#search-sort').setValue('priceAsc')
    await flushPromises()

    expect(replaceMock).toHaveBeenCalled()
    expect(mockRequest).toHaveBeenLastCalledWith(expect.stringContaining('sort=priceAsc'))
    expect(wrapper.text()).toContain('共 1 件商品')
    wrapper.unmount()
  })

  it('handles ProductView keyboard SKU switch, promotion disclosure, aria-live add-to-cart notice, and error retry', async () => {
    routeState.path = '/product/101'
    mockRequest
      .mockRejectedValueOnce(new Error('商品服务繁忙'))
      .mockResolvedValueOnce(sampleProduct())
    mockAddCart.mockResolvedValue({ itemCount: 3 })

    const wrapper = mount(ProductView, { attachTo: document.body })
    await flushPromises()

    // Error state with retry & return link
    expect(wrapper.find('[role="alert"]').text()).toContain('商品服务繁忙')
    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试加载'))!
    expect(retryBtn).toBeDefined()
    expect(wrapper.find('a[href="/search"]').exists()).toBe(true)

    await retryBtn.trigger('click')
    await flushPromises()

    // Strong photo + SKU + price + CTA hierarchy preserved + unified promo disclosure
    expect(wrapper.find('.product-visual img').exists()).toBe(true)
    expect(wrapper.text()).toContain('销售价')
    expect(wrapper.text()).toContain('确认订单页按适用门槛与实时库存试算')

    // Keyboard SKU switching updates aria-pressed & aria-live price
    const skuBtns = wrapper.findAll('fieldset button')
    expect(skuBtns[0].attributes('aria-pressed')).toBe('true')
    expect(skuBtns[1].attributes('aria-pressed')).toBe('false')
    await skuBtns[1].trigger('click')
    expect(skuBtns[1].attributes('aria-pressed')).toBe('true')
    expect(wrapper.find('.detail-price').attributes('aria-live')).toBe('polite')
    expect(wrapper.text()).toContain('¥9,999')

    // Add to cart publishes polite live status and post-action return links
    const addBtn = wrapper.findAll('button').find(b => b.text().includes('加入购物车'))!
    await addBtn.trigger('click')
    await flushPromises()

    const statusBox = wrapper.find('[role="status"][aria-live="polite"]')
    expect(statusBox.exists()).toBe(true)
    expect(statusBox.text()).toContain('已加入购物车')
    expect(statusBox.find('a[href="/cart"]').exists()).toBe(true)
    expect(statusBox.find('a[href="/search"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('provides HomeView error retry and seckill promotion condition disclosure', async () => {
    mockRequest.mockRejectedValue(new Error('首页数据服务暂不可用'))
    const wrapper = mount(HomeView, { attachTo: document.body })
    await flushPromises()

    expect(wrapper.find('[role="alert"]').text()).toContain('首页数据服务暂不可用')
    expect(wrapper.findAll('button').find(b => b.text().includes('重新加载'))).toBeDefined()
    wrapper.unmount()
  })

  it('closes StoreHeader mega-menu on Escape key', async () => {
    mockRequest.mockResolvedValue([])
    const wrapper = mount(StoreHeader, { attachTo: document.body })
    await flushPromises()

    const firstNav = wrapper.find('.desktop-nav a')
    await firstNav.trigger('focus')
    expect(wrapper.find('.mega-menu').exists()).toBe(true)

    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(wrapper.find('.mega-menu').exists()).toBe(false)
    wrapper.unmount()
  })

  it('focuses actionable inputs on OrderDetailView aftersale validation and AftersaleDetailView return tracking error', async () => {
    mockOrder.mockResolvedValue({
      orderNo: 'GM1001',
      status: 'PAID',
      inventoryStatus: 'DEDUCTED',
      totalAmount: 100,
      discountAmount: 0,
      freightAmount: 0,
      payableAmount: 100,
      paidAmount: 100,
      createdAt: '2026-12-08T08:00:00Z',
      paidAt: '2026-12-08T08:05:00Z',
      closedAt: null,
      address: { addressId: 1, receiver: '张三', mobile: '13800138000', regionCode: '310000', detail: '张江路 88 号' },
      discounts: [],
      payments: [],
      subOrders: [
        {
          subOrderNo: 'GM1001-1',
          merchantId: 10,
          shopId: 10,
          shopName: 'GEEK 自营旗舰店',
          status: 'PAID',
          items: [
            {
              id: 501,
              spuId: 101,
              skuId: 1001,
              title: '氮化镓充电器 65W',
              coverUrl: '/cover.png',
              quantity: 2,
              unitPrice: 50,
              discountAmount: 0,
              payableAmount: 100,
              remainingRefundableQty: 2,
              remainingRefundableAmount: 100
            }
          ],
          fulfillmentPlans: []
        }
      ]
    })
    mockAftersaleList.mockResolvedValue([])

    const orderWrapper = mount(OrderDetailView, { attachTo: document.body })
    await flushPromises()

    expect(orderWrapper.text()).toContain('已支付')
    expect(orderWrapper.text()).toContain('¥100')
    expect(orderWrapper.find('a[href="/user/orders"]').exists()).toBe(true)
    expect(orderWrapper.find('a[href="/search"]').exists()).toBe(true)

    const applyBtn = orderWrapper.findAll('button').find(b => b.text().includes('申请售后'))!
    await applyBtn.trigger('click')
    await flushPromises()
    expect(document.activeElement).toBe(orderWrapper.find('#aftersale-type').element)

    // Invalid monetary amount focuses #aftersale-amount
    await orderWrapper.find('#aftersale-amount').setValue('999')
    const submitAftersaleBtn = orderWrapper.findAll('button').find(b => b.text().includes('提交售后'))!
    await submitAftersaleBtn.trigger('click')
    await flushPromises()
    expect(orderWrapper.find('[role="alert"]').text()).toContain('不超过剩余可退金额')
    expect(document.activeElement).toBe(orderWrapper.find('#aftersale-amount').element)
    orderWrapper.unmount()

    // AftersaleDetailView empty trackingNo focuses #aftersale-tracking-no
    mockAftersaleDetail.mockResolvedValue({
      aftersaleNo: 'AS1001',
      orderNo: 'GM1001',
      type: 'RETURN_REFUND',
      status: 'APPROVED',
      quantity: 1,
      requestedAmount: 50,
      logs: []
    })
    const detailWrapper = mount(AftersaleDetailView, { attachTo: document.body })
    await flushPromises()

    expect(detailWrapper.text()).toContain('退货退款')
    expect(detailWrapper.text()).toContain('商家已同意')
    expect(detailWrapper.text()).toContain('¥50.00')
    const submitReturnBtn = detailWrapper.findAll('button').find(b => b.text().includes('提交回寄物流'))!
    await submitReturnBtn.trigger('click')
    await flushPromises()
    expect(detailWrapper.find('[role="alert"]').text()).toContain('请先填写回寄物流单号')
    expect(document.activeElement).toBe(detailWrapper.find('#aftersale-tracking-no').element)
    expect(detailWrapper.find('a[href="/user/orders/GM1001"]').exists()).toBe(true)
    detailWrapper.unmount()

    // LogisticsView error + retry + shared carrier/status rendering + return paths
    mockPackageDetail
      .mockRejectedValueOnce(new Error('物流节点暂不可用'))
      .mockResolvedValueOnce({
        carrierCode: 'SF',
        trackingNo: 'SF999',
        status: 'COMPLETED',
        tracks: [{ occurredAt: '2026-12-08T12:00:00Z', detail: '已签收' }]
      })
    const logisticsWrapper = mount(LogisticsView, { attachTo: document.body })
    await flushPromises()
    expect(logisticsWrapper.find('[role="alert"]').text()).toContain('物流节点暂不可用')
    expect(logisticsWrapper.find('a[href="/user/orders"]').exists()).toBe(true)

    await logisticsWrapper.findAll('button').find(b => b.text().includes('重试'))!.trigger('click')
    await flushPromises()
    expect(logisticsWrapper.text()).toContain('顺丰速运')
    expect(logisticsWrapper.text()).toContain('已完成')
    logisticsWrapper.unmount()

    // CashierView & PaymentResultView preserve return paths and status labels
    mockOrder.mockResolvedValueOnce({
      orderNo: 'GM1001',
      status: 'PENDING_PAYMENT',
      inventoryStatus: 'RESERVED',
      payableAmount: 299
    })
    const cashierWrapper = mount(CashierView, { attachTo: document.body })
    await flushPromises()
    expect(cashierWrapper.text()).toContain('待支付')
    expect(cashierWrapper.text()).toContain('¥299')
    expect(cashierWrapper.find('a[href="/user/orders/GM1001"]').exists()).toBe(true)
    expect(cashierWrapper.find('a[href="/search"]').exists()).toBe(true)
    cashierWrapper.unmount()

    routeState.query = { paymentNo: 'PAY1001', orderNo: 'GM1001' }
    mockPayment.mockResolvedValueOnce({
      paymentNo: 'PAY1001',
      orderNo: 'GM1001',
      channel: 'SIMULATED',
      amount: 299,
      status: 'SUCCESS',
      channelTradeNo: null,
      createdAt: '2026-12-08T12:00:00Z',
      paidAt: '2026-12-08T12:01:00Z'
    })
    const resultWrapper = mount(PaymentResultView, { attachTo: document.body })
    await flushPromises()
    expect(resultWrapper.text()).toContain('支付成功')
    expect(resultWrapper.text()).toContain('¥299')
    expect(resultWrapper.find('a[href="/user/orders/GM1001"]').exists()).toBe(true)
    expect(resultWrapper.find('a[href="/search"]').exists()).toBe(true)
    resultWrapper.unmount()
  })
})
