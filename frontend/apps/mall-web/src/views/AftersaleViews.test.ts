import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import AftersaleListView from './AftersaleListView.vue'
import AftersaleDetailView from './AftersaleDetailView.vue'
import OrderDetailView from './OrderDetailView.vue'
import LogisticsView from './LogisticsView.vue'

const pushMock = vi.fn()
const routeState = {
  params: { no: 'AS1001', orderNo: 'GM1001', packageNo: 'PKG1001' },
  query: {} as Record<string, string>,
  fullPath: '/user/aftersales'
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

const mockAftersaleList = vi.fn()
const mockAftersaleDetail = vi.fn()
const mockAftersaleApply = vi.fn()
const mockAftersaleCancel = vi.fn()
const mockAftersaleReturnLogistics = vi.fn()
const mockAftersaleArbitration = vi.fn()
const mockPackageDetail = vi.fn()
const mockPackageReceive = vi.fn()
vi.mock('../api/phase4', () => ({
  aftersaleApi: {
    list: (...args: unknown[]) => mockAftersaleList(...args),
    detail: (...args: unknown[]) => mockAftersaleDetail(...args),
    apply: (...args: unknown[]) => mockAftersaleApply(...args),
    cancel: (...args: unknown[]) => mockAftersaleCancel(...args),
    returnLogistics: (...args: unknown[]) => mockAftersaleReturnLogistics(...args),
    arbitration: (...args: unknown[]) => mockAftersaleArbitration(...args)
  },
  logisticsApi: {
    packageDetail: (...args: unknown[]) => mockPackageDetail(...args),
    receive: (...args: unknown[]) => mockPackageReceive(...args)
  }
}))

const mockOrder = vi.fn()
const mockCancelOrder = vi.fn()
vi.mock('../api/trade', () => ({
  tradeApi: {
    order: (...args: unknown[]) => mockOrder(...args),
    cancel: (...args: unknown[]) => mockCancelOrder(...args)
  }
}))

beforeEach(() => {
  pushMock.mockReset()
  mockAftersaleList.mockReset()
  mockAftersaleDetail.mockReset()
  mockAftersaleApply.mockReset()
  mockAftersaleCancel.mockReset()
  mockAftersaleReturnLogistics.mockReset()
  mockAftersaleArbitration.mockReset()
  mockPackageDetail.mockReset()
  mockPackageReceive.mockReset()
  mockOrder.mockReset()
  mockCancelOrder.mockReset()
  routeState.params = { no: 'AS1001', orderNo: 'GM1001', packageNo: 'PKG1001' }
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('Batch 03: AftersaleListView & native table (Historical Experiment #2)', () => {
  it('renders 1 real-shaped aftersale row in semantic native table without el-table errors', async () => {
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})

    mockAftersaleList.mockResolvedValue([
      {
        aftersaleNo: 'AS20261208001',
        orderNo: 'GM20261208001',
        type: 'RETURN_REFUND',
        status: 'COMPLETED',
        requestedAmount: 100,
        approvedAmount: 100,
        createdAt: '2026-12-08T10:00:00Z'
      }
    ])

    const wrapper = mount(AftersaleListView)
    await flushPromises()

    const warnings = warnSpy.mock.calls.map(c => c.join(' ')).join('\n')
    const errors = errorSpy.mock.calls.map(c => c.join(' ')).join('\n')
    expect(warnings).not.toContain('el-table')
    expect(errors).not.toContain('Cannot destructure')

    expect(wrapper.find('table').exists()).toBe(true)
    expect(wrapper.find('thead').exists()).toBe(true)
    expect(wrapper.find('tbody').exists()).toBe(true)
    expect(wrapper.findAll('th[scope="col"]').length).toBeGreaterThanOrEqual(5)
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    expect(wrapper.text()).toContain('AS20261208001')
    expect(wrapper.text()).toContain('GM20261208001')
    expect(wrapper.find('a[href="/user/aftersales/AS20261208001"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('supports empty and error + retry states on AftersaleListView', async () => {
    mockAftersaleList
      .mockRejectedValueOnce(new Error('售后列表加载失败'))
      .mockResolvedValueOnce([])

    const wrapper = mount(AftersaleListView)
    await flushPromises()
    expect(wrapper.text()).toContain('售后列表加载失败')

    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试'))
    expect(retryBtn).toBeDefined()
    await retryBtn!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('暂无售后记录')
    wrapper.unmount()
  })
})

describe('Batch 03: AftersaleDetailView & LogisticsView without Element Plus', () => {
  it('renders native logs table, handles APPROVED return logistics, and renders COMPLETED closed state', async () => {
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    mockAftersaleDetail
      .mockResolvedValueOnce({
        aftersaleNo: 'AS1001',
        orderNo: 'GM1001',
        orderItemId: 501,
        type: 'RETURN_REFUND',
        quantity: 1,
        reason: '规格买错',
        status: 'APPROVED',
        requestedAmount: 33.33,
        estimatedAmount: 33.33,
        approvedAmount: 33.33,
        actualRefundAmount: null,
        createdAt: '2026-12-08T10:00:00Z',
        logs: [
          { fromStatus: null, toStatus: 'APPLIED', operatorType: 'USER', reason: '规格买错', createdAt: '2026-12-08T10:00:00Z' },
          { fromStatus: 'APPLIED', toStatus: 'APPROVED', operatorType: 'MERCHANT', reason: '同意退货', createdAt: '2026-12-08T10:05:00Z' }
        ]
      })
      .mockResolvedValueOnce({
        aftersaleNo: 'AS1001',
        orderNo: 'GM1001',
        orderItemId: 501,
        type: 'RETURN_REFUND',
        quantity: 1,
        reason: '规格买错',
        status: 'COMPLETED',
        requestedAmount: 33.33,
        estimatedAmount: 33.33,
        approvedAmount: 33.33,
        actualRefundAmount: 33.33,
        createdAt: '2026-12-08T10:00:00Z',
        logs: [
          { fromStatus: 'RETURNING', toStatus: 'COMPLETED', operatorType: 'SYSTEM', reason: '模拟退款已完成', createdAt: '2026-12-08T10:20:00Z' }
        ]
      })
    mockAftersaleReturnLogistics.mockResolvedValue({ status: 'RETURNING' })

    const wrapper = mount(AftersaleDetailView)
    await flushPromises()

    expect(warnSpy.mock.calls.map(c => c.join(' ')).join('\n')).not.toContain('el-table')
    expect(wrapper.find('table').exists()).toBe(true)
    expect(wrapper.findAll('th[scope="col"]').length).toBeGreaterThanOrEqual(3)

    const input = wrapper.find('input')
    await input.setValue('SF1234567890')
    const submitBtn = wrapper.findAll('button').find(b => b.text().includes('提交回寄物流'))!
    await submitBtn.trigger('click')
    await flushPromises()

    expect(mockAftersaleReturnLogistics).toHaveBeenCalledWith('AS1001', 'SF1234567890')
    expect(wrapper.find('input').exists()).toBe(false)
    expect(wrapper.text()).toContain('33.33')
    wrapper.unmount()
  })

  it('renders LogisticsView tracks without el-timeline warnings', async () => {
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    mockPackageDetail.mockResolvedValue({
      carrierCode: 'SF',
      trackingNo: 'SF999',
      status: 'IN_TRANSIT',
      tracks: [
        { occurredAt: '2026-12-08T09:00:00Z', detail: '上海仓已揽收' },
        { occurredAt: '2026-12-08T12:00:00Z', detail: '派送中' }
      ]
    })

    const wrapper = mount(LogisticsView)
    await flushPromises()

    expect(warnSpy.mock.calls.map(c => c.join(' ')).join('\n')).not.toContain('el-timeline')
    expect(wrapper.text()).toContain('上海仓已揽收')
    expect(wrapper.text()).toContain('派送中')
    wrapper.unmount()
  })
})

describe('Batch 03: OrderDetailView prorated refund estimate & demo boundaries', () => {
  it('shows remaining refundable qty/amount, recomputes default refund amount on quantity change, and states demo boundaries', async () => {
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
              quantity: 3,
              unitPrice: 33.34,
              discountAmount: 0,
              payableAmount: 100,
              remainingRefundableQty: 2,
              remainingRefundableAmount: 66.67
            }
          ],
          fulfillmentPlans: []
        }
      ]
    })
    mockAftersaleList.mockResolvedValue([
      {
        aftersaleNo: 'AS0999',
        orderNo: 'GM1001',
        orderItemId: 501,
        type: 'REFUND_ONLY',
        quantity: 1,
        status: 'COMPLETED',
        requestedAmount: 33.33,
        approvedAmount: 33.33,
        actualRefundAmount: 33.33
      }
    ])

    const wrapper = mount(OrderDetailView)
    await flushPromises()

    expect(wrapper.text()).toContain('剩余可退')
    expect(wrapper.text()).toContain('2')
    expect(wrapper.text()).toContain('66.67')

    const applyBtn = wrapper.findAll('button').find(b => b.text().includes('申请售后'))!
    await applyBtn.trigger('click')

    const qtyInput = wrapper.find('input[type="number"]')
    const amountInput = wrapper.findAll('input[type="number"]')[1]

    // Default starts at remaining qty 2 -> 66.67
    expect((qtyInput.element as HTMLInputElement).value).toBe('2')
    expect((amountInput.element as HTMLInputElement).value).toBe('66.67')

    // Adjust quantity from 2 -> 1 -> prorated down = floor(66.67 * 1 / 2) = 33.33
    await qtyInput.setValue('1')
    expect((amountInput.element as HTMLInputElement).value).toBe('33.33')

    // Adjust back to remaining 2 -> absorbs tail = 66.67
    await qtyInput.setValue('2')
    expect((amountInput.element as HTMLInputElement).value).toBe('66.67')

    // Product boundary notice aligned with PRODUCT.md
    expect(wrapper.text()).toContain('模拟')
    wrapper.unmount()
  })
})
