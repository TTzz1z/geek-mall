import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { inject, provide, reactive } from 'vue'
import FulfillmentAftersaleView from './FulfillmentAftersaleView.vue'

const requestMock = vi.fn()
const msgSuccessMock = vi.fn()
const msgWarningMock = vi.fn()
const msgErrorMock = vi.fn()

const routeState = reactive({
  path: '/fulfillments'
})

const sessionState = reactive({
  principal: {
    userId: 1,
    username: 'ops_admin',
    audience: 'BACKOFFICE',
    merchantId: null as number | null,
    shopId: null as number | null,
    roles: ['SYSTEM_ADMIN'],
    permissions: ['*']
  }
})

vi.mock('vue-router', () => ({
  useRoute: () => routeState
}))

vi.mock('../session', () => ({
  useSessionStore: () => sessionState
}))

vi.mock('../api', () => ({
  adminApi: {
    request: (...args: unknown[]) => requestMock(...args)
  }
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    success: (...args: unknown[]) => msgSuccessMock(...args),
    warning: (...args: unknown[]) => msgWarningMock(...args),
    error: (...args: unknown[]) => msgErrorMock(...args)
  }
}))

const elementStubs = {
  'el-button': {
    props: ['loading', 'type', 'disabled', 'link'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
  },
  'el-table': {
    props: ['data', 'emptyText'],
    template: `
      <div class="stub-table">
        <div v-if="!data || !data.length" class="stub-empty">{{ emptyText }}</div>
        <div v-for="(row, idx) in data" :key="row.fulfillmentNo || row.aftersaleNo || row.subOrderNo || row.id || idx" class="stub-row" :data-row-index="idx">
          <slot :row="row" />
        </div>
        <div class="stub-cols" style="display:none"><slot /></div>
      </div>
    `
  },
  'el-table-column': {
    props: ['label', 'prop'],
    template: '<div class="stub-col" :data-label="label"><slot :row="{}" /></div>'
  },
  'el-dialog': {
    props: ['modelValue', 'title'],
    emits: ['update:modelValue'],
    template: '<div v-if="modelValue" class="stub-dialog" :data-title="title"><h3>{{ title }}</h3><slot /><div class="stub-dialog-footer"><slot name="footer" /></div></div>'
  },
  'el-form': {
    template: '<form><slot /></form>'
  },
  'el-form-item': {
    props: ['label'],
    template: '<div class="stub-form-item"><label>{{ label }}</label><slot /></div>'
  },
  'el-select': {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>'
  },
  'el-option': {
    props: ['label', 'value'],
    template: '<option :value="value">{{ label }}</option>'
  },
  'el-input': {
    props: ['modelValue', 'placeholder'],
    emits: ['update:modelValue'],
    template: '<input :value="modelValue" :placeholder="placeholder" @input="$emit(\'update:modelValue\', $event.target.value)" />'
  },
  'el-input-number': {
    props: ['modelValue', 'min', 'step', 'controlsPosition', 'size'],
    emits: ['update:modelValue'],
    template: '<input type="number" :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />'
  }
}

// Because Vue template slots inside el-table use <el-table-column><template #default="{ row }">
// we test rendered text using a thin Table+Column renderer that passes row down.
const fullTableStubs = {
  ...elementStubs,
  'el-table': {
    props: ['data', 'emptyText'],
    setup(props: { data?: any[] }) {
      provide('tableData', () => props.data ?? [])
      return {}
    },
    template: `
      <div class="stub-table">
        <div v-if="!data || !data.length">{{ emptyText }}</div>
        <slot v-if="data && data.length" />
      </div>
    `
  },
  'el-table-column': {
    props: ['label', 'prop'],
    setup() {
      const tableData = inject<() => any[]>('tableData', () => [])
      return { tableData }
    },
    template: `
      <div class="stub-col" :data-label="label">
        <div v-for="(row, idx) in tableData()" :key="idx" class="stub-cell">
          <slot :row="row">{{ prop ? row[prop] : '' }}</slot>
        </div>
      </div>
    `
  }
}

const mountedWrappers: Array<ReturnType<typeof mount>> = []

function mountView() {
  const wrapper = mount(FulfillmentAftersaleView, {
    global: {
      directives: { loading: () => {} },
      stubs: fullTableStubs
    }
  })
  mountedWrappers.push(wrapper)
  return wrapper
}

beforeEach(() => {
  routeState.path = '/fulfillments'
  sessionState.principal = {
    userId: 1,
    username: 'ops_admin',
    audience: 'BACKOFFICE',
    merchantId: null,
    shopId: null,
    roles: ['SYSTEM_ADMIN'],
    permissions: ['*']
  }
  requestMock.mockReset()
  msgSuccessMock.mockReset()
  msgWarningMock.mockReset()
  msgErrorMock.mockReset()
})

afterEach(() => {
  while (mountedWrappers.length) {
    mountedWrappers.pop()?.unmount()
  }
  vi.restoreAllMocks()
})

describe('FulfillmentAftersaleView', () => {
  it('renders PICKING as 待拣货 with tone-info and keeps stockoutCount === 0', async () => {
    requestMock.mockImplementation((url: string) => {
      if (url === '/api/v1/admin/fulfillments') {
        return Promise.resolve([
          {
            fulfillmentNo: 'FF1001',
            orderNo: 'GM1001',
            merchantId: 1,
            warehouseId: 9001,
            status: 'PICKING',
            carrierCode: 'SF',
            itemSummary: '极客机械键盘 × 1',
            createdAt: '2026-12-08T09:30:00Z'
          }
        ])
      }
      if (url.startsWith('/api/v1/admin/arbitrations')) {
        return Promise.resolve([])
      }
      return Promise.resolve({})
    })

    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-testid="picking-count"]').text()).toBe('1')
    expect(wrapper.find('[data-testid="stockout-count"]').text()).toBe('0')

    const badge = wrapper.find('.status-badge')
    expect(badge.exists()).toBe(true)
    expect(badge.classes()).toContain('tone-info')
    expect(badge.classes()).not.toContain('tone-danger')
    expect(badge.text()).toContain('待拣货')
    expect(badge.text()).not.toContain('缺货阻断')

    // Table shows human-readable business names, internal codes live in detail view
    const tableText = wrapper.find('.stub-table').text()
    expect(tableText).toContain('华东智能履约中心')
    expect(tableText).toContain('GEEK SELECT 自营旗舰店')
    expect(tableText).toContain('顺丰速运')
    expect(tableText).not.toContain('FF1001')

    // Opening detail reveals internal IDs/codes
    requestMock.mockResolvedValueOnce({
      fulfillmentNo: 'FF1001',
      orderNo: 'GM1001',
      merchantId: 1,
      warehouseId: 9001,
      userId: 88,
      status: 'PICKING',
      items: [{ orderItemId: 501, skuId: 11001, quantity: 1, shippedQty: 0 }],
      packages: []
    })
    await wrapper.find('.fulfillment-detail-btn').trigger('click')
    await flushPromises()

    const dialogText = wrapper.find('.stub-dialog').text()
    expect(dialogText).toContain('FF1001')
    expect(dialogText).toContain('GM1001')
    expect(dialogText).toContain('501')
    expect(dialogText).toContain('11001')
  })

  it('increments stockoutCount only for STOCKOUT_BLOCKED and preserves queue & filters across force-split-ship with confirmation', async () => {
    const rows = [
      {
        fulfillmentNo: 'FF2001',
        orderNo: 'GM2001',
        merchantId: 1,
        warehouseId: 9001,
        status: 'PICKING',
        carrierCode: 'SF',
        itemSummary: '极客旗舰耳机 × 1',
        createdAt: '2026-12-08T09:00:00Z'
      },
      {
        fulfillmentNo: 'FF2002',
        orderNo: 'GM2002',
        merchantId: 2,
        merchantName: '声学实验室店铺',
        warehouseId: 9002,
        status: 'STOCKOUT_BLOCKED',
        carrierCode: 'JD',
        itemSummary: '桌面声卡 × 1',
        createdAt: '2026-12-08T09:10:00Z'
      }
    ]

    let shipPosted = false
    requestMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === '/api/v1/admin/fulfillments') {
        return Promise.resolve(
          shipPosted
            ? [
                { ...rows[0], status: 'PARTIAL_SHIPPED' },
                rows[1]
              ]
            : rows
        )
      }
      if (url === '/api/v1/admin/fulfillments/FF2001') {
        return Promise.resolve({
          ...rows[0],
          items: [{ orderItemId: 701, skuId: 12001, quantity: 2, shippedQty: 0 }],
          packages: []
        })
      }
      if (url === '/api/v1/admin/fulfillments/FF2001/force-split-ship' && init?.method === 'POST') {
        shipPosted = true
        return Promise.resolve({ packageNo: 'PK701', status: 'PARTIAL_SHIPPED' })
      }
      if (url.startsWith('/api/v1/admin/arbitrations')) {
        return Promise.resolve([])
      }
      return Promise.resolve({})
    })

    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-testid="picking-count"]').text()).toBe('1')
    expect(wrapper.find('[data-testid="stockout-count"]').text()).toBe('1')

    // Filter to 待拣货 queue + search + carrier SF
    await wrapper.find('[data-queue="picking"]').trigger('click')
    await wrapper.find('#fulfillment-search-input').setValue('旗舰耳机')
    await wrapper.find('#fulfillment-carrier-select').setValue('SF')
    await flushPromises()
    expect((wrapper.find('#fulfillment-carrier-select').element as HTMLSelectElement).value).toBe('SF')

    expect(wrapper.find('.stub-table').text()).toContain('极客旗舰耳机')
    expect(wrapper.find('.stub-table').text()).not.toContain('桌面声卡')

    // Click 强制拆单发货 -> fill tracking number -> click 下一步：确认发货
    await wrapper.find('.fulfillment-intervene').trigger('click')
    await flushPromises()

    const trackingInput = wrapper.find('input[placeholder="请输入运单号"]')
    await trackingInput.setValue('SF99887766')

    const nextBtn = wrapper.findAll('.stub-dialog-footer button').find((b) => b.text().includes('确认发货'))!
    await nextBtn.trigger('click')
    await flushPromises()

    // Explicit confirmation dialog names target object & outcome BEFORE API POST
    const confirmBox = wrapper.find('[data-testid="confirm-dialog"]')
    expect(confirmBox.exists()).toBe(true)
    expect(confirmBox.text()).toContain('FF2001')
    expect(confirmBox.text()).toContain('GM2001')
    expect(confirmBox.text()).toContain('SF99887766')
    expect(confirmBox.text()).toContain('部分发货')
    expect(shipPosted).toBe(false)

    await wrapper.find('[data-testid="confirm-submit-btn"]').trigger('click')
    await flushPromises()
    expect(shipPosted).toBe(true)

    // Queue tab, search keyword, and carrier filter persist after action
    expect(wrapper.find('[data-queue="picking"]').classes()).toContain('active')
    expect((wrapper.find('#fulfillment-search-input').element as HTMLInputElement).value).toBe('旗舰耳机')
    expect((wrapper.find('#fulfillment-carrier-select').element as HTMLSelectElement).value).toBe('SF')
    expect(wrapper.find('[data-testid="live-status"]').text()).toContain('FF2001')
  })

  it('requires explicit confirmation before rejecting an aftersale in merchant queue and preserves queue/filter state', async () => {
    routeState.path = '/aftersales'
    sessionState.principal = {
      userId: 2,
      username: 'merchant_1',
      audience: 'BACKOFFICE',
      merchantId: 1,
      shopId: 101,
      roles: ['MERCHANT'],
      permissions: ['merchant:order:view']
    }

    let rejected = false
    requestMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === '/api/v1/merchant/aftersales') {
        return Promise.resolve([
          {
            aftersaleNo: 'AS3001',
            orderNo: 'GM3001',
            type: 'RETURN_REFUND',
            status: rejected ? 'REJECTED' : 'APPLIED',
            reason: '外观轻微划痕',
            requestedAmount: 199,
            approvedAmount: 0
          }
        ])
      }
      if (url.startsWith('/api/v1/merchant/aftersales/AS3001/reject') && init?.method === 'POST') {
        rejected = true
        return Promise.resolve({ aftersaleNo: 'AS3001', status: 'REJECTED' })
      }
      return Promise.resolve([])
    })

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-queue="review"]').trigger('click')
    await wrapper.find('#aftersale-search-input').setValue('划痕')
    await flushPromises()

    const rejectBtn = wrapper.findAll('button').find((b) => b.text() === '驳回')!
    await rejectBtn.trigger('click')
    await flushPromises()

    await wrapper.find('#reject-reason-input').setValue('已过七天无理由期限')
    const stepBtn = wrapper.findAll('.stub-dialog-footer button').find((b) => b.text().includes('确认驳回'))!
    await stepBtn.trigger('click')
    await flushPromises()

    const confirmBox = wrapper.find('[data-testid="confirm-dialog"]')
    expect(confirmBox.exists()).toBe(true)
    expect(confirmBox.text()).toContain('AS3001')
    expect(confirmBox.text()).toContain('已驳回')
    expect(rejected).toBe(false)

    await wrapper.find('[data-testid="confirm-submit-btn"]').trigger('click')
    await flushPromises()
    expect(rejected).toBe(true)
    expect(wrapper.find('[data-queue="review"]').classes()).toContain('active')
    expect((wrapper.find('#aftersale-search-input').element as HTMLInputElement).value).toBe('划痕')
  })

  it('consumes paginated /api/v1/merchant/orders endpoint and fetches next page cleanly', async () => {
    routeState.path = '/orders'
    sessionState.principal = {
      userId: 2,
      username: 'merchant_1',
      audience: 'BACKOFFICE',
      merchantId: 2001,
      shopId: 3001,
      roles: ['MERCHANT'],
      permissions: ['merchant:order:view']
    }

    const requestedUrls: string[] = []
    requestMock.mockImplementation((url: string) => {
      requestedUrls.push(url)
      if (url === '/api/v1/merchant/orders?page=1&pageSize=20') {
        return Promise.resolve({
          items: [
            {
              orderNo: 'GM-P1',
              subOrderNo: 'GM-P1-1',
              merchantId: 2001,
              shopName: '极客旗舰店',
              payableAmount: 299,
              status: 'PAID',
              createdAt: '2026-12-08T10:00:00Z',
              items: [{ title: '极客机械键盘', quantity: 1 }]
            }
          ],
          page: 1,
          pageSize: 20,
          total: 25,
          totalPages: 2,
          hasMore: true
        })
      }
      if (url === '/api/v1/merchant/orders?page=2&pageSize=20') {
        return Promise.resolve({
          items: [
            {
              orderNo: 'GM-P2',
              subOrderNo: 'GM-P2-1',
              merchantId: 2001,
              shopName: '极客旗舰店',
              payableAmount: 199,
              status: 'SHIPPED',
              createdAt: '2026-12-08T09:00:00Z',
              items: [{ title: '极客无线鼠标', quantity: 1 }]
            }
          ],
          page: 2,
          pageSize: 20,
          total: 25,
          totalPages: 2,
          hasMore: false
        })
      }
      return Promise.resolve([])
    })

    const wrapper = mountView()
    await flushPromises()

    expect(requestedUrls).toEqual(['/api/v1/merchant/orders?page=1&pageSize=20'])
    expect(wrapper.find('[data-testid="merchant-order-total"]').text()).toContain('25')
    expect(wrapper.find('.stub-table').text()).toContain('极客机械键盘')
    expect(wrapper.find('[data-testid="pagination-summary"]').text()).toContain('第 1 / 2 页 · 共 25 条')

    await wrapper.find('[data-testid="pagination-next"]').trigger('click')
    await flushPromises()

    expect(requestedUrls).toEqual([
      '/api/v1/merchant/orders?page=1&pageSize=20',
      '/api/v1/merchant/orders?page=2&pageSize=20'
    ])
    expect(wrapper.find('.stub-table').text()).toContain('极客无线鼠标')
    expect(wrapper.find('[data-testid="pagination-summary"]').text()).toContain('第 2 / 2 页 · 共 25 条')
  })
})
