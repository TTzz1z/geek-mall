import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import CheckoutView from './CheckoutView.vue'
import ProductView from './ProductView.vue'

const pushMock = vi.fn()
const routeState = {
  params: { spuId: '101' },
  query: {} as Record<string, string>,
  fullPath: '/checkout'
}

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: () => routeState,
    useRouter: () => ({ push: pushMock }),
    RouterLink: {
      props: ['to'],
      template: '<a :href="typeof to === \'string\' ? to : JSON.stringify(to)"><slot /></a>'
    }
  }
})

const mockRequest = vi.fn()
vi.mock('../api', () => ({
  mallApi: { request: (...args: unknown[]) => mockRequest(...args) }
}))

const mockPreview = vi.fn()
const mockCreateOrder = vi.fn()
const mockAddCart = vi.fn()
vi.mock('../api/trade', () => ({
  tradeApi: {
    preview: (...args: unknown[]) => mockPreview(...args),
    createOrder: (...args: unknown[]) => mockCreateOrder(...args),
    addCart: (...args: unknown[]) => mockAddCart(...args)
  }
}))

const mockAddressList = vi.fn()
const mockMyCoupons = vi.fn()
vi.mock('../api/phase4', () => ({
  addressApi: {
    list: (...args: unknown[]) => mockAddressList(...args)
  },
  marketingApi: {
    myCoupons: (...args: unknown[]) => mockMyCoupons(...args)
  }
}))

const mockRefreshCart = vi.fn()
vi.mock('../stores/cart-summary', () => ({
  useCartSummaryStore: () => ({ refresh: mockRefreshCart })
}))

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function makePreview(payableAmount: number, token: string) {
  return {
    checkoutToken: token,
    expiresAt: '2026-12-08T12:00:00Z',
    address: {
      addressId: 1,
      receiver: '张三',
      mobile: '13800138000',
      regionCode: '310000',
      detail: '浦东新区张江路 88 号'
    },
    totalAmount: 100,
    discountAmount: 100 - payableAmount,
    freightAmount: 0,
    payableAmount,
    discountType: 'COUPON',
    discountSourceId: '1',
    promotionLines: payableAmount < 100
      ? [{ type: 'COUPON', sourceId: '1', label: '优惠券抵扣', amount: 100 - payableAmount }]
      : [],
    items: [
      {
        cartItemId: 0,
        spuId: 101,
        skuId: 1001,
        merchantId: 10,
        shopId: 10,
        shopName: 'GEEK 自营旗舰店',
        title: 'GeekBook Pro 14',
        coverUrl: '/cover.png',
        skuCode: 'SKU-1001',
        unitPrice: 100,
        quantity: 1,
        subtotal: 100,
        discountAmount: 100 - payableAmount,
        payableAmount
      }
    ],
    shopGroups: [
      {
        shopId: 10,
        merchantId: 10,
        shopName: 'GEEK 自营旗舰店',
        totalAmount: 100,
        discountAmount: 100 - payableAmount,
        payableAmount,
        items: [
          {
            cartItemId: 0,
            spuId: 101,
            skuId: 1001,
            merchantId: 10,
            shopId: 10,
            shopName: 'GEEK 自营旗舰店',
            title: 'GeekBook Pro 14',
            coverUrl: '/cover.png',
            skuCode: 'SKU-1001',
            unitPrice: 100,
            quantity: 1,
            subtotal: 100,
            discountAmount: 100 - payableAmount,
            payableAmount
          }
        ],
        warehousePlans: [{ warehouseId: 9001, warehouseName: '上海仓', skuId: 1001, quantity: 1 }]
      }
    ]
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
  mockRequest.mockReset()
  mockPreview.mockReset()
  mockCreateOrder.mockReset()
  mockAddCart.mockReset()
  mockAddressList.mockReset()
  mockMyCoupons.mockReset()
  mockRefreshCart.mockReset()
  routeState.params = { spuId: '101' }
  routeState.query = { items: '11' }
  routeState.fullPath = '/checkout?items=11'
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('Batch 02: CheckoutView requote guard & out-of-order protection', () => {
  it('ignores out-of-order requote responses, blocks stale token while requoting, and submits latest token (Historical Experiment #1)', async () => {
    mockAddressList.mockResolvedValue([
      { id: 1, receiver: '张三', mobile: '13800138000', regionCode: '310000', regionName: '上海市', detail: '张江路 88 号', isDefault: true }
    ])
    mockMyCoupons.mockResolvedValue([
      { id: 10, name: '满100减10', discountAmount: 10, status: 'UNUSED' },
      { id: 20, name: '满100减20', discountAmount: 20, status: 'UNUSED' }
    ])

    const d90 = deferred<ReturnType<typeof makePreview>>()
    const d80 = deferred<ReturnType<typeof makePreview>>()
    mockPreview
      .mockResolvedValueOnce(makePreview(100, 'token-100'))
      .mockReturnValueOnce(d90.promise)
      .mockReturnValueOnce(d80.promise)
    mockCreateOrder.mockResolvedValue({ orderNo: 'GM20261208001' })

    const wrapper = mount(CheckoutView)
    await flushPromises()

    expect(wrapper.text()).toContain('¥100')
    expect(wrapper.text()).toContain('张三')
    expect(wrapper.text()).toContain('13800138000')
    expect(wrapper.text()).toContain('张江路 88 号')

    const selects = wrapper.findAll('select')
    const couponSelect = selects[1]

    // First coupon change -> triggers requote 90 (pending)
    await couponSelect.setValue('10')

    // Stale token-100 must NOT be submittable while requoting
    const submitBtnWhileLoading = wrapper.findAll('button').find(b => b.text().includes('提交订单') || b.text().includes('试算') || b.text().includes('计算'))
    expect(submitBtnWhileLoading?.attributes('disabled')).toBeDefined()
    if (submitBtnWhileLoading) {
      await submitBtnWhileLoading.trigger('click')
    }
    expect(mockCreateOrder).not.toHaveBeenCalled()

    // Second coupon change -> triggers requote 80 (pending)
    await couponSelect.setValue('20')

    // 80 returns FIRST
    d80.resolve(makePreview(80, 'token-80'))
    await flushPromises()
    expect(wrapper.text()).toContain('¥80')

    // 90 returns SECOND (out-of-order!) — must NOT overwrite 80
    d90.resolve(makePreview(90, 'token-90'))
    await flushPromises()
    expect(wrapper.text()).toContain('¥80')
    expect(wrapper.text()).not.toContain('¥90')

    // Submit after 80 settles uses token-80
    const submitBtn = wrapper.findAll('button').find(b => b.text().includes('提交订单'))!
    expect(submitBtn.attributes('disabled')).toBeUndefined()
    await submitBtn.trigger('click')
    await flushPromises()

    expect(mockCreateOrder).toHaveBeenCalledTimes(1)
    expect(mockCreateOrder.mock.calls[0][0].checkoutToken).toBe('token-80')
    wrapper.unmount()
  })

  it('blocks submit when requote fails, provides retry, and keeps a single Idempotency-Key per intent', async () => {
    mockAddressList.mockResolvedValue([
      { id: 1, receiver: '张三', mobile: '13800138000', regionCode: '310000', regionName: '上海市', detail: '张江路 88 号', isDefault: true }
    ])
    mockMyCoupons.mockResolvedValue([
      { id: 10, name: '满100减10', discountAmount: 10, status: 'UNUSED' }
    ])
    mockPreview
      .mockResolvedValueOnce(makePreview(100, 'token-100'))
      .mockRejectedValueOnce(new Error('优惠券试算服务暂时不可用'))
      .mockResolvedValueOnce(makePreview(90, 'token-90'))
    mockCreateOrder
      .mockRejectedValueOnce(new Error('网络超时'))
      .mockResolvedValueOnce({ orderNo: 'GM20261208002' })

    const wrapper = mount(CheckoutView)
    await flushPromises()

    const couponSelect = wrapper.findAll('select')[1]
    await couponSelect.setValue('10')
    await flushPromises()

    // Requote failed: error shown, submit disabled, retry button exists
    expect(wrapper.text()).toContain('优惠券试算服务暂时不可用')
    const submitFailed = wrapper.findAll('button').find(b => b.text().includes('提交订单'))
    if (submitFailed) {
      expect(submitFailed.attributes('disabled')).toBeDefined()
    }
    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试'))
    expect(retryBtn).toBeDefined()
    await retryBtn!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('¥90')
    const submitBtn = wrapper.findAll('button').find(b => b.text().includes('提交订单'))!
    await submitBtn.trigger('click')
    await flushPromises()
    await submitBtn.trigger('click')
    await flushPromises()

    expect(mockCreateOrder).toHaveBeenCalledTimes(2)
    expect(mockCreateOrder.mock.calls[0][1]).toBe(mockCreateOrder.mock.calls[1][1])
    wrapper.unmount()
  })

  it('separates address load failure with retry from empty address list', async () => {
    mockAddressList
      .mockRejectedValueOnce(new Error('地址服务超时'))
      .mockResolvedValueOnce([])
    mockMyCoupons.mockResolvedValue([])

    const wrapper = mount(CheckoutView)
    await flushPromises()

    expect(wrapper.text()).toContain('地址服务超时')
    expect(wrapper.text()).not.toContain('暂无地址')
    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试'))
    expect(retryBtn).toBeDefined()

    await retryBtn!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('暂无地址')
    wrapper.unmount()
  })

  it('supports BUY_NOW mode preview payload without cartItemIds', async () => {
    routeState.query = { mode: 'buyNow', skuId: '2002', quantity: '2' }
    routeState.fullPath = '/checkout?mode=buyNow&skuId=2002&quantity=2'
    mockAddressList.mockResolvedValue([
      { id: 1, receiver: '李四', mobile: '13900139000', regionCode: '310000', regionName: '上海市', detail: '世纪大道 1 号', isDefault: true }
    ])
    mockMyCoupons.mockResolvedValue([])
    mockPreview.mockResolvedValue(makePreview(199, 'token-buy-now'))

    const wrapper = mount(CheckoutView)
    await flushPromises()

    expect(mockPreview).toHaveBeenCalledTimes(1)
    expect(mockPreview.mock.calls[0][0]).toMatchObject({
      source: 'BUY_NOW',
      directItem: { skuId: 2002, quantity: 2 },
      addressId: 1
    })
    wrapper.unmount()
  })
})

describe('Batch 06: CheckoutView keyboard flow, label associations, promo disclosures & error focus', () => {
  it('associates form labels, discloses promotion rules, and moves focus onto fixable element/error region on failure', async () => {
    mockAddressList.mockResolvedValue([
      { id: 1, receiver: '张三', mobile: '13800138000', regionCode: '310000', regionName: '上海市', detail: '张江路 88 号', isDefault: true }
    ])
    mockMyCoupons.mockResolvedValue([
      { id: 10, name: '满100减10', discountAmount: 10, minAmount: 100, status: 'UNUSED' }
    ])
    mockPreview
      .mockResolvedValueOnce(makePreview(100, 'token-100'))
      .mockResolvedValueOnce(makePreview(100, 'token-100-fixed'))
      .mockRejectedValueOnce(new Error('优惠券试算服务异常'))
      .mockResolvedValueOnce(makePreview(90, 'token-90'))
    mockCreateOrder.mockRejectedValueOnce(new Error('结算令牌已失效，请重新试算'))

    const wrapper = mount(CheckoutView, { attachTo: document.body })
    await flushPromises()

    // Label associations & promo disclosure & return paths
    expect(wrapper.find('label[for="checkout-address"]').exists()).toBe(true)
    expect(wrapper.find('label[for="checkout-coupon"]').exists()).toBe(true)
    expect(wrapper.find('label[for="checkout-points"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('切换地址、优惠券或积分将刷新结算快照并作废旧令牌')
    expect(wrapper.text()).toContain('满 ¥100 可用')
    expect(wrapper.find('a[href="/cart"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/search"]').exists()).toBe(true)

    // Invalid points input moves focus directly onto #checkout-points (not lost at body)
    const pointsInput = wrapper.find('#checkout-points')
    await pointsInput.setValue('-5')
    await flushPromises()

    expect(wrapper.find('#checkout-points-error').text()).toContain('不小于 0 的整数')
    expect(pointsInput.attributes('aria-invalid')).toBe('true')
    expect(document.activeElement).toBe(pointsInput.element)

    // Fix points back to 0 (triggers requote) then select coupon that fails requote -> focus moves to actionable retry button
    await pointsInput.setValue('0')
    await flushPromises()
    const couponSelect = wrapper.find('#checkout-coupon')
    await couponSelect.setValue('10')
    await flushPromises()

    expect(wrapper.find('[role="alert"]').text()).toContain('优惠券试算服务异常')
    const quoteRetryBtn = wrapper.findAll('button').find(b => b.text().includes('重试试算'))!
    expect(document.activeElement).toBe(quoteRetryBtn.element)

    // Retry succeeds -> submit fails -> focus moves to submitError alert region (not body)
    await quoteRetryBtn.trigger('click')
    await flushPromises()
    const submitBtn = wrapper.findAll('button').find(b => b.text().includes('提交订单'))!
    await submitBtn.trigger('click')
    await flushPromises()

    const submitAlert = wrapper.find('.checkout-summary [role="alert"]')
    expect(submitAlert.exists()).toBe(true)
    expect(submitAlert.text()).toContain('结算令牌已失效')
    expect(document.activeElement).toBe(submitAlert.element)
    expect(document.activeElement).not.toBe(document.body)

    wrapper.unmount()
  })

  it('moves focus to address retry button when retrying failed address load still fails', async () => {
    mockAddressList
      .mockRejectedValueOnce(new Error('地址服务超时'))
      .mockRejectedValueOnce(new Error('地址服务仍不可用'))
    mockMyCoupons.mockResolvedValue([])

    const wrapper = mount(CheckoutView, { attachTo: document.body })
    await flushPromises()

    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试加载地址'))!
    await retryBtn.trigger('click')
    await flushPromises()

    const updatedRetryBtn = wrapper.findAll('button').find(b => b.text().includes('重试加载地址'))!
    expect(document.activeElement).toBe(updatedRetryBtn.element)
    wrapper.unmount()
  })
})

describe('Batch 02: ProductView buy-now without mutating cart & accurate price label', () => {
  it('navigates directly to checkout with mode=buyNow without calling addCart and updates SKU price label', async () => {
    mockRequest.mockResolvedValue({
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
    })

    const wrapper = mount(ProductView)
    await flushPromises()

    expect(wrapper.text()).not.toContain('到手价')
    expect(wrapper.text()).toContain('销售价')
    expect(wrapper.text()).toContain('¥7,999')

    // Switch SKU
    const skuBtn2 = wrapper.findAll('fieldset button').find(b => b.text().includes('32G / 1T'))!
    await skuBtn2.trigger('click')
    expect(wrapper.text()).toContain('¥9,999')

    // Click 立即购买
    const buyNowBtn = wrapper.findAll('button').find(b => b.text().includes('立即购买'))!
    await buyNowBtn.trigger('click')
    await flushPromises()

    expect(mockAddCart).not.toHaveBeenCalled()
    expect(pushMock).toHaveBeenCalledWith({
      path: '/checkout',
      query: { mode: 'buyNow', skuId: '1002', quantity: '1' }
    })
    wrapper.unmount()
  })
})
