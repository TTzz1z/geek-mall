<script setup lang="ts">
import { ElButton } from 'element-plus/es/components/button/index'
import { ElDialog } from 'element-plus/es/components/dialog/index'
import { ElForm, ElFormItem } from 'element-plus/es/components/form/index'
import { ElInput } from 'element-plus/es/components/input/index'
import { ElInputNumber } from 'element-plus/es/components/input-number/index'
import { ElOption, ElSelect } from 'element-plus/es/components/select/index'
import { ElTable, ElTableColumn } from 'element-plus/es/components/table/index'
import { ElLoadingDirective as vLoading } from 'element-plus/es/components/loading/index'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/form/style/css'
import 'element-plus/es/components/form-item/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/input-number/style/css'
import 'element-plus/es/components/loading/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/option/style/css'
import 'element-plus/es/components/select/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { PhArrowsClockwise as ArrowsClockwise } from '@phosphor-icons/vue'
import { adminApi } from '../api'
import MerchantWorkflow from './MerchantWorkflow.vue'
import { isMerchantWorkspace } from '../rbac'
import { useSessionStore } from '../session'
import {
  CARRIER_LABELS,
  countStockoutBlocked,
  formatAdminTime,
  formatCny,
  formatDateTime,
  getAftersaleStatusMeta,
  getAftersaleTypeLabel,
  getArbitrationStatusMeta,
  getCarrierLabel,
  getFulfillmentStatusMeta,
  getOrderStatusMeta,
  getStatusIconSpec
} from '../status'

type FulfillmentQueueKey = 'all' | 'picking' | 'shipping' | 'stockout' | 'arbitration'
type AftersaleQueueKey = 'all' | 'review' | 'returning' | 'arbitration'
type ArbitrationQueueKey = 'pending' | 'decided' | 'all'

interface ConfirmDialogState {
  open: boolean
  title: string
  targetLabel: string
  outcomeText: string
  confirmLabel: string
  danger: boolean
  busy: boolean
  onConfirm: (() => Promise<void>) | null
}

const WAREHOUSE_NAMES: Record<number, string> = {
  9001: '华东智能履约中心',
  9002: '华南区域配送中心',
  9003: '华北极客优选仓'
}

const route = useRoute()
const session = useSessionStore()
const isMerchant = computed(() => isMerchantWorkspace(session.principal))
const isOrdersPage = computed(() => route.path === '/orders' || route.path === '/fulfillments')
const isMerchantOrderPage = computed(() => route.path === '/orders' && isMerchant.value)
const isAftersalePage = computed(() => route.path === '/aftersales')

const merchantOrders = ref<any[]>([])
const merchantOrderTotal = ref(0)
const merchantOrderTotalPages = ref(1)
const merchantOrderHasMore = ref(false)
const merchantOrderServerPaged = ref(true)
const merchantOrderPageSize = 20
const fulfillments = ref<any[]>([])
const aftersales = ref<any[]>([])
const arbitrations = ref<any[]>([])

const loading = ref(false)
const loadError = ref('')
const liveAnnouncement = ref('')

// Persistent filter / queue / search / pagination state across actions
const fulfillmentQueue = ref<FulfillmentQueueKey>('all')
const aftersaleQueue = ref<AftersaleQueueKey>('all')
const arbitrationQueue = ref<ArbitrationQueueKey>('pending')
const searchKeyword = ref('')
const carrierFilter = ref('')
const aftersaleTypeFilter = ref('')
const currentPage = ref(1)
const pageSize = 8

// Detail modal
const detailOpen = ref(false)
const detailLoading = ref(false)
const detailKind = ref<'fulfillment' | 'order' | 'aftersale' | 'arbitration'>('fulfillment')
const detailRecord = ref<any>(null)

// Ship modal
const shipDialog = ref(false)
const selectedFulfillment = ref<any>(null)
const shipForm = reactive({
  fulfillmentNo: '',
  carrierCode: 'SF',
  trackingNo: '',
  orderItemId: 0,
  quantity: 1
})

// Aftersale approve / reject modal
const approveAmount = ref<number | null>(null)
const approveReason = ref('核实符合售后规范，同意处理')
const rejectDialog = ref(false)
const rejectTarget = ref<any>(null)
const rejectReason = ref('')

// Arbitration decision modal
const arbDialog = ref(false)
const arbTarget = ref<any>(null)
const arbDecision = ref<'APPROVED' | 'REJECTED'>('APPROVED')
const arbReason = ref('平台核实凭证后支持用户诉求')

// Explicit confirmation dialog before dangerous actions
const confirmState = reactive<ConfirmDialogState>({
  open: false,
  title: '',
  targetLabel: '',
  outcomeText: '',
  confirmLabel: '确认执行',
  danger: true,
  busy: false,
  onConfirm: null
})

function merchantDisplayName(row: any): string {
  if (row?.shopName) return String(row.shopName)
  if (row?.merchantName) return String(row.merchantName)
  const id = Number(row?.merchantId)
  if (id === 1) return 'GEEK SELECT 自营旗舰店'
  if (Number.isFinite(id) && id > 0) return `认证商家 #${id}`
  return '平台自营店铺'
}

function warehouseDisplayName(row: any): string {
  if (row?.warehouseName) return String(row.warehouseName)
  const id = Number(row?.warehouseId)
  if (Number.isFinite(id) && WAREHOUSE_NAMES[id]) return WAREHOUSE_NAMES[id]
  if (Number.isFinite(id) && id > 0) return `区域履约仓 #${id}`
  return '中心履约仓'
}

function fulfillmentSummary(row: any): string {
  if (row?.itemSummary) return String(row.itemSummary)
  if (Array.isArray(row?.items) && row.items.length) return orderItemSummary(row.items)
  const meta = getFulfillmentStatusMeta(row?.status)
  return `${merchantDisplayName(row)} · ${meta.label}履约包裹`
}

function orderItemSummary(items?: any[]): string {
  return (items || []).map((item: any) => `${item.title || '商品'} × ${item.quantity ?? 1}`).join('、') || '—'
}

function badgeIcon(tone: string) {
  return getStatusIconSpec(tone)
}

// Fulfillment queue metrics (PICKING MUST NOT increment stockoutCount)
const pickingCount = computed(() =>
  fulfillments.value.filter((f) => String(f.status).toUpperCase() === 'PICKING').length
)
const toShipCount = computed(() =>
  fulfillments.value.filter((f) => String(f.status).toUpperCase() === 'PARTIAL_SHIPPED').length
)
const stockoutCount = computed(() => countStockoutBlocked(fulfillments.value))
const pendingArbitrationCount = computed(() =>
  arbitrations.value.filter((a) => String(a.status).toUpperCase() === 'PENDING').length
)

// Aftersale queue metrics
const pendingReviewCount = computed(() =>
  aftersales.value.filter((a) => String(a.status).toUpperCase() === 'APPLIED').length
)
const returningCount = computed(() =>
  aftersales.value.filter((a) => String(a.status).toUpperCase() === 'RETURNING').length
)
const aftersaleArbitratingCount = computed(() =>
  aftersales.value.filter((a) => String(a.status).toUpperCase() === 'ARBITRATING').length
)

const fulfillmentQueues = computed(() => {
  const base: Array<{ key: FulfillmentQueueKey; label: string; count: number; tone: string }> = [
    { key: 'all', label: '全部履约', count: fulfillments.value.length, tone: 'neutral' },
    { key: 'picking', label: '待拣货', count: pickingCount.value, tone: 'info' },
    { key: 'shipping', label: '待发货', count: toShipCount.value, tone: 'warning' },
    { key: 'stockout', label: '缺货阻断', count: stockoutCount.value, tone: 'danger' }
  ]
  if (!isMerchant.value) {
    base.push({
      key: 'arbitration',
      label: '待仲裁',
      count: pendingArbitrationCount.value,
      tone: 'warning'
    })
  }
  return base
})

const aftersaleQueues = computed(() => [
  { key: 'all' as const, label: '全部售后', count: aftersales.value.length, tone: 'neutral' },
  { key: 'review' as const, label: '待审核', count: pendingReviewCount.value, tone: 'warning' },
  { key: 'returning' as const, label: '待入库', count: returningCount.value, tone: 'info' },
  { key: 'arbitration' as const, label: '待仲裁', count: aftersaleArbitratingCount.value, tone: 'danger' }
])

const arbitrationQueues = computed(() => [
  { key: 'pending' as const, label: '待仲裁', count: pendingArbitrationCount.value, tone: 'warning' },
  {
    key: 'decided' as const,
    label: '已裁决',
    count: arbitrations.value.filter((a) => String(a.status).toUpperCase() === 'DECIDED').length,
    tone: 'success'
  },
  { key: 'all' as const, label: '全部仲裁', count: arbitrations.value.length, tone: 'neutral' }
])

function matchesSearch(fields: Array<unknown>): boolean {
  const q = searchKeyword.value.trim().toLowerCase()
  if (!q) return true
  return fields.some((field) => String(field ?? '').toLowerCase().includes(q))
}

const filteredFulfillments = computed(() => {
  return fulfillments.value.filter((row) => {
    const st = String(row.status ?? '').toUpperCase()
    if (fulfillmentQueue.value === 'picking' && st !== 'PICKING') return false
    if (fulfillmentQueue.value === 'shipping' && st !== 'PARTIAL_SHIPPED') return false
    if (fulfillmentQueue.value === 'stockout' && !getFulfillmentStatusMeta(st).isStockout) return false
    if (carrierFilter.value && String(row.carrierCode || 'SF').toUpperCase() !== carrierFilter.value) return false
    return matchesSearch([
      merchantDisplayName(row),
      warehouseDisplayName(row),
      fulfillmentSummary(row),
      getCarrierLabel(row.carrierCode),
      getFulfillmentStatusMeta(row.status).label,
      row.fulfillmentNo,
      row.orderNo
    ])
  })
})

const filteredMerchantOrders = computed(() => {
  return merchantOrders.value.filter((row) =>
    matchesSearch([
      orderItemSummary(row.items),
      getOrderStatusMeta(row.status).label,
      row.subOrderNo,
      row.orderNo
    ])
  )
})

const filteredAftersales = computed(() => {
  return aftersales.value.filter((row) => {
    const st = String(row.status ?? '').toUpperCase()
    if (aftersaleQueue.value === 'review' && st !== 'APPLIED') return false
    if (aftersaleQueue.value === 'returning' && st !== 'RETURNING') return false
    if (aftersaleQueue.value === 'arbitration' && st !== 'ARBITRATING') return false
    if (aftersaleTypeFilter.value && String(row.type || '').toUpperCase() !== aftersaleTypeFilter.value) return false
    return matchesSearch([
      getAftersaleTypeLabel(row.type),
      getAftersaleStatusMeta(row.status).label,
      row.title,
      row.reason,
      row.aftersaleNo,
      row.orderNo
    ])
  })
})

const filteredArbitrations = computed(() => {
  return arbitrations.value.filter((row) => {
    const st = String(row.status ?? '').toUpperCase()
    if (arbitrationQueue.value === 'pending' && st !== 'PENDING') return false
    if (arbitrationQueue.value === 'decided' && st !== 'DECIDED') return false
    if (aftersaleTypeFilter.value && String(row.type || '').toUpperCase() !== aftersaleTypeFilter.value) return false
    return matchesSearch([
      getAftersaleTypeLabel(row.type),
      getArbitrationStatusMeta(row.status).label,
      row.reason,
      row.decisionReason,
      row.aftersaleNo,
      row.orderNo
    ])
  })
})

const activeList = computed(() => {
  if (isMerchantOrderPage.value) return filteredMerchantOrders.value
  if (isOrdersPage.value && !isAftersalePage.value) {
    return fulfillmentQueue.value === 'arbitration' ? filteredArbitrations.value : filteredFulfillments.value
  }
  return isMerchant.value ? filteredAftersales.value : filteredArbitrations.value
})

const totalPages = computed(() => {
  if (isMerchantOrderPage.value && merchantOrderServerPaged.value) {
    return Math.max(1, merchantOrderTotalPages.value)
  }
  const size = isMerchantOrderPage.value ? merchantOrderPageSize : pageSize
  return Math.max(1, Math.ceil(activeList.value.length / size))
})

const pagedRows = computed(() => {
  if (isMerchantOrderPage.value && merchantOrderServerPaged.value) {
    return filteredMerchantOrders.value
  }
  const size = isMerchantOrderPage.value ? merchantOrderPageSize : pageSize
  const page = Math.min(Math.max(1, currentPage.value), totalPages.value)
  const start = (page - 1) * size
  return activeList.value.slice(start, start + size)
})

const totalDisplayCount = computed(() =>
  isMerchantOrderPage.value && merchantOrderServerPaged.value
    ? merchantOrderTotal.value
    : activeList.value.length
)

const showPagination = computed(() => {
  if (isMerchantOrderPage.value && merchantOrderServerPaged.value) {
    return merchantOrderTotalPages.value > 1 || merchantOrderTotal.value > merchantOrderPageSize
  }
  const size = isMerchantOrderPage.value ? merchantOrderPageSize : pageSize
  return activeList.value.length > size
})

const hasActiveFilters = computed(() => {
  if (searchKeyword.value.trim() || carrierFilter.value || aftersaleTypeFilter.value) return true
  if (isOrdersPage.value && !isMerchantOrderPage.value) return fulfillmentQueue.value !== 'all'
  if (isAftersalePage.value && isMerchant.value) return aftersaleQueue.value !== 'all'
  if (isAftersalePage.value && !isMerchant.value) return arbitrationQueue.value !== 'pending'
  return false
})

function clampPagination() {
  if (currentPage.value > totalPages.value) {
    currentPage.value = totalPages.value
  }
  if (currentPage.value < 1) {
    currentPage.value = 1
  }
}

function selectFulfillmentQueue(key: FulfillmentQueueKey) {
  fulfillmentQueue.value = key
  currentPage.value = 1
  const q = fulfillmentQueues.value.find((item) => item.key === key)
  liveAnnouncement.value = `已切换至${q?.label || key}队列，共 ${filteredFulfillments.value.length} 条记录`
}

function selectAftersaleQueue(key: AftersaleQueueKey) {
  aftersaleQueue.value = key
  currentPage.value = 1
  const q = aftersaleQueues.value.find((item) => item.key === key)
  liveAnnouncement.value = `已切换至${q?.label || key}队列，共 ${filteredAftersales.value.length} 条记录`
}

function selectArbitrationQueue(key: ArbitrationQueueKey) {
  arbitrationQueue.value = key
  currentPage.value = 1
  const q = arbitrationQueues.value.find((item) => item.key === key)
  liveAnnouncement.value = `已切换至${q?.label || key}队列，共 ${filteredArbitrations.value.length} 条记录`
}

function onFilterChange() {
  if (!isMerchantOrderPage.value) {
    currentPage.value = 1
  }
}

async function goToPage(nextPage: number) {
  const target = Math.min(Math.max(1, nextPage), totalPages.value)
  if (target === currentPage.value) return
  currentPage.value = target
  if (isMerchantOrderPage.value && merchantOrderServerPaged.value) {
    await load(false)
  }
}

function resetFilters() {
  searchKeyword.value = ''
  carrierFilter.value = ''
  aftersaleTypeFilter.value = ''
  fulfillmentQueue.value = 'all'
  aftersaleQueue.value = 'all'
  arbitrationQueue.value = 'pending'
  currentPage.value = 1
  liveAnnouncement.value = '已清空筛选条件'
}

function canShipFulfillment(row: any): boolean {
  const st = String(row?.status ?? '').toUpperCase()
  return st !== 'SHIPPED' && st !== 'COMPLETED' && st !== 'CANCELLED'
}

async function load(preserveLive = false) {
  loading.value = true
  loadError.value = ''
  try {
    if (isMerchantOrderPage.value) {
      try {
        const res = await adminApi.request<any>(
          `/api/v1/merchant/orders?page=${currentPage.value}&pageSize=${merchantOrderPageSize}`
        )
        if (Array.isArray(res)) {
          merchantOrderServerPaged.value = false
          merchantOrders.value = res
          merchantOrderTotal.value = res.length
          merchantOrderTotalPages.value = Math.max(1, Math.ceil(res.length / merchantOrderPageSize))
          merchantOrderHasMore.value = currentPage.value < merchantOrderTotalPages.value
        } else {
          merchantOrderServerPaged.value = true
          merchantOrders.value = Array.isArray(res?.items) ? res.items : []
          merchantOrderTotal.value = Number(res?.total ?? merchantOrders.value.length)
          merchantOrderTotalPages.value = Math.max(1, Number(res?.totalPages ?? 1))
          merchantOrderHasMore.value = Boolean(res?.hasMore)
          if (Number(res?.page) > 0) {
            currentPage.value = Number(res.page)
          }
        }
        if (!preserveLive) {
          liveAnnouncement.value = `已加载第 ${currentPage.value} / ${merchantOrderTotalPages.value} 页，本页 ${merchantOrders.value.length} 条，共 ${merchantOrderTotal.value} 条商家子订单`
        }
      } catch (e) {
        merchantOrders.value = []
        merchantOrderTotal.value = 0
        merchantOrderTotalPages.value = 1
        merchantOrderHasMore.value = false
        loadError.value = e instanceof Error ? e.message : '商家订单加载失败'
        ElMessage.error(loadError.value)
      }
    } else if (isOrdersPage.value || !isAftersalePage.value) {
      const path = isMerchant.value ? '/api/v1/merchant/fulfillments' : '/api/v1/admin/fulfillments'
      try {
        fulfillments.value = await adminApi.request<any[]>(path)
        if (!preserveLive) {
          liveAnnouncement.value = `履约队列已刷新：待拣货 ${pickingCount.value} 单，缺货阻断 ${stockoutCount.value} 单`
        }
      } catch (e) {
        fulfillments.value = []
        loadError.value = e instanceof Error ? e.message : '履约列表加载失败'
        ElMessage.error(loadError.value)
      }
      if (!isMerchant.value) {
        try {
          arbitrations.value = await adminApi.request<any[]>('/api/v1/admin/arbitrations?status=ALL')
        } catch {
          // Optional cross-queue count; keep primary fulfillment state clean
        }
      }
    }

    if (isAftersalePage.value) {
      if (isMerchant.value) {
        try {
          aftersales.value = await adminApi.request<any[]>('/api/v1/merchant/aftersales')
          if (!preserveLive) {
            liveAnnouncement.value = `售后队列已刷新：待审核 ${pendingReviewCount.value} 单，待入库 ${returningCount.value} 单`
          }
        } catch (e) {
          aftersales.value = []
          loadError.value = e instanceof Error ? e.message : '售后列表加载失败'
          ElMessage.error(loadError.value)
        }
      } else {
        try {
          arbitrations.value = await adminApi.request<any[]>('/api/v1/admin/arbitrations?status=ALL')
          if (!preserveLive) {
            liveAnnouncement.value = `仲裁队列已刷新：待仲裁 ${pendingArbitrationCount.value} 单`
          }
        } catch (e) {
          arbitrations.value = []
          loadError.value = e instanceof Error ? e.message : '仲裁列表加载失败'
          ElMessage.error(loadError.value)
        }
      }
    }
  } finally {
    clampPagination()
    loading.value = false
  }
}

async function openDetail(kind: 'fulfillment' | 'order' | 'aftersale' | 'arbitration', row: any) {
  detailKind.value = kind
  detailRecord.value = row
  detailOpen.value = true
  if (kind === 'fulfillment' && row?.fulfillmentNo) {
    detailLoading.value = true
    const path = isMerchant.value
      ? `/api/v1/merchant/fulfillments/${row.fulfillmentNo}`
      : `/api/v1/admin/fulfillments/${row.fulfillmentNo}`
    try {
      detailRecord.value = await adminApi.request<any>(path)
    } catch {
      // Fall back to row snapshot
    } finally {
      detailLoading.value = false
    }
  }
}

async function updateWorkflow(result: Record<string, unknown>) {
  const caseNo = detailRecord.value?.aftersaleNo
  if (!caseNo || (result.aftersaleNo && result.aftersaleNo !== caseNo)) return
  detailRecord.value = { ...detailRecord.value, ...result }
  await load()
}

async function openIntervene(row: any) {
  const path = isMerchant.value
    ? `/api/v1/merchant/fulfillments/${row.fulfillmentNo}`
    : `/api/v1/admin/fulfillments/${row.fulfillmentNo}`
  try {
    selectedFulfillment.value = await adminApi.request<any>(path)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载履约明细失败')
    return
  }
  shipForm.fulfillmentNo = row.fulfillmentNo
  shipForm.carrierCode = row.carrierCode || selectedFulfillment.value?.packages?.[0]?.carrierCode || 'SF'
  shipForm.trackingNo = ''
  const first =
    (selectedFulfillment.value?.items || []).find((i: any) => (i.shippedQty || 0) < (i.quantity || 0)) ||
    selectedFulfillment.value?.items?.[0]
  if (first) {
    shipForm.orderItemId = first.orderItemId
    shipForm.quantity = Math.max(1, (first.quantity || 1) - (first.shippedQty || 0))
  } else {
    shipForm.orderItemId = 0
    shipForm.quantity = 1
  }
  shipDialog.value = true
}

function requestForceSplitShipConfirm() {
  if (!shipForm.trackingNo.trim()) {
    ElMessage.warning('请输入有效的物流单号')
    return
  }
  const actionText = isMerchant.value ? '拆单发货' : '强制拆单发货'
  confirmState.title = `确认${actionText}`
  confirmState.targetLabel = `履约单 ${shipForm.fulfillmentNo}（关联订单 ${selectedFulfillment.value?.orderNo || '—'} · ${warehouseDisplayName(selectedFulfillment.value || {})}）`
  confirmState.outcomeText = `将使用 ${getCarrierLabel(shipForm.carrierCode)}（运单号 ${shipForm.trackingNo.trim()}）发出订单项 #${shipForm.orderItemId} 共 ${shipForm.quantity} 件。提交后将生成物流包裹并扣减待发数量，履约状态将变更为“部分发货”或“已发货”。`
  confirmState.confirmLabel = `确认执行${actionText}`
  confirmState.danger = !isMerchant.value
  confirmState.onConfirm = async () => {
    const path = isMerchant.value
      ? `/api/v1/merchant/fulfillments/${shipForm.fulfillmentNo}/ship`
      : `/api/v1/admin/fulfillments/${shipForm.fulfillmentNo}/force-split-ship`
    await adminApi.request(path, {
      method: 'POST',
      body: JSON.stringify({
        carrierCode: shipForm.carrierCode,
        trackingNo: shipForm.trackingNo.trim(),
        lines: [{ orderItemId: shipForm.orderItemId, quantity: shipForm.quantity }]
      })
    })
    ElMessage.success(`已执行${actionText}`)
    liveAnnouncement.value = `履约单 ${shipForm.fulfillmentNo} 已完成${actionText}`
    shipDialog.value = false
    await load(true)
  }
  confirmState.open = true
}

function requestApproveConfirm(row: any) {
  const resolved = approveAmount.value != null ? approveAmount.value : row.requestedAmount
  confirmState.title = '确认通过售后审核'
  confirmState.targetLabel = `售后单 ${row.aftersaleNo}（关联订单 ${row.orderNo} · ${getAftersaleTypeLabel(row.type)}）`
  confirmState.outcomeText = `审核金额为 ${formatCny(resolved)}。确认通过后，仅退款/换货/维修将直接推进履约闭环，退货退款将等待买家填写回寄物流。`
  confirmState.confirmLabel = '确认通过售后'
  confirmState.danger = false
  confirmState.onConfirm = async () => {
    const params = new URLSearchParams()
    if (approveAmount.value != null) {
      params.set('amount', String(approveAmount.value))
      if (approveReason.value.trim()) params.set('reason', approveReason.value.trim())
    }
    const qs = params.toString() ? `?${params.toString()}` : ''
    await adminApi.request(`/api/v1/merchant/aftersales/${row.aftersaleNo}/approve${qs}`, { method: 'POST' })
    ElMessage.success('售后审核已通过')
    liveAnnouncement.value = `售后单 ${row.aftersaleNo} 已审核通过`
    await load(true)
  }
  confirmState.open = true
}

function openRejectModal(row: any) {
  rejectTarget.value = row
  rejectReason.value = ''
  rejectDialog.value = true
}

function requestRejectConfirm() {
  if (!rejectTarget.value || !rejectReason.value.trim()) {
    ElMessage.warning('请填写驳回原因')
    return
  }
  const target = rejectTarget.value
  const reason = rejectReason.value.trim()
  confirmState.title = '确认驳回售后申请'
  confirmState.targetLabel = `售后单 ${target.aftersaleNo}（关联订单 ${target.orderNo} · ${getAftersaleTypeLabel(target.type)}）`
  confirmState.outcomeText = `驳回原因：“${reason}”。确认后该售后单将变更为“已驳回”且不会发起退款，消费者可随后发起平台仲裁。`
  confirmState.confirmLabel = '确认驳回售后'
  confirmState.danger = true
  confirmState.onConfirm = async () => {
    await adminApi.request(
      `/api/v1/merchant/aftersales/${target.aftersaleNo}/reject?reason=${encodeURIComponent(reason)}`,
      { method: 'POST' }
    )
    ElMessage.success('已驳回售后申请')
    liveAnnouncement.value = `售后单 ${target.aftersaleNo} 已驳回`
    rejectDialog.value = false
    await load(true)
  }
  confirmState.open = true
}

function requestReceiveConfirm(row: any) {
  confirmState.title = '确认仓审入库'
  confirmState.targetLabel = `售后单 ${row.aftersaleNo}（关联订单 ${row.orderNo} · ${getAftersaleTypeLabel(row.type)}）`
  confirmState.outcomeText = '确认仓库已收货验收后，退货退款单将自动推进至“退款处理中”，换货/维修单将标记为完成。'
  confirmState.confirmLabel = '确认仓审入库'
  confirmState.danger = true
  confirmState.onConfirm = async () => {
    await adminApi.request(`/api/v1/merchant/aftersales/${row.aftersaleNo}/receive`, { method: 'POST' })
    ElMessage.success('仓审入库完成')
    liveAnnouncement.value = `售后单 ${row.aftersaleNo} 已完成仓审入库`
    await load(true)
  }
  confirmState.open = true
}

function openArbModal(row: any) {
  arbTarget.value = row
  arbDecision.value = 'APPROVED'
  arbReason.value = row.reason ? `核实原因：${row.reason}` : '平台核实后支持用户诉求'
  arbDialog.value = true
}

function requestArbitrationConfirm() {
  if (!arbTarget.value || !arbReason.value.trim()) {
    ElMessage.warning('请填写裁决理由')
    return
  }
  const target = arbTarget.value
  const decision = arbDecision.value
  const reason = arbReason.value.trim()
  confirmState.title = '确认提交平台仲裁裁决'
  confirmState.targetLabel = `仲裁单 #${target.id}（售后单 ${target.aftersaleNo} · 订单 ${target.orderNo}）`
  confirmState.outcomeText =
    decision === 'APPROVED'
      ? `裁决结果：支持用户（理由：“${reason}”）。提交后将把售后单推进至同意/退款闭环。`
      : `裁决结果：驳回诉求（理由：“${reason}”）。提交后将维持驳回结果并结束仲裁。`
  confirmState.confirmLabel = '确认提交裁决'
  confirmState.danger = true
  confirmState.onConfirm = async () => {
    await adminApi.request(
      `/api/v1/admin/arbitrations/${target.id}/decide?decision=${decision}&reason=${encodeURIComponent(reason)}`,
      { method: 'POST' }
    )
    ElMessage.success('仲裁裁决已提交')
    liveAnnouncement.value = `仲裁单 #${target.id} 已完成裁决`
    arbDialog.value = false
    await load(true)
  }
  confirmState.open = true
}

async function executeConfirmedAction() {
  if (!confirmState.onConfirm || confirmState.busy) return
  confirmState.busy = true
  try {
    await confirmState.onConfirm()
    confirmState.open = false
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '操作失败')
  } finally {
    confirmState.busy = false
  }
}

watch(
  () => route.path,
  () => {
    currentPage.value = 1
    load(false)
  }
)
onMounted(() => load(false))
</script>

<template>
  <section class="commerce-page fulfillment-page" v-loading="loading">
    <!-- Accessible live announcement region -->
    <p class="sr-only" aria-live="polite" data-testid="live-status">{{ liveAnnouncement }}</p>

    <header class="fulfillment-heading">
      <div>
        <h2>{{ isAftersalePage ? (isMerchant ? '售后审核队列' : '售后与平台仲裁') : isMerchantOrderPage ? '商家交易子订单' : '订单履约队列' }}</h2>
        <p class="fulfillment-sub">
          {{
            isAftersalePage
              ? '按待审核、待入库与待仲裁分队列处理，高风险操作均需二次确认。'
              : '区分正常待拣货（PICKING）与缺货阻断（STOCKOUT_BLOCKED），保障履约队列清晰可控。'
          }}
        </p>
      </div>
      <div class="fulfillment-heading-actions">
        <el-button class="fulfillment-refresh" :loading="loading" @click="load(false)">
          <ArrowsClockwise :size="15" weight="bold" />
          刷新数据
        </el-button>
      </div>
    </header>

    <div v-if="loadError" class="fulfillment-error-banner" role="alert">
      <div>
        <strong>数据加载异常</strong>
        <span>{{ loadError }}</span>
      </div>
      <button type="button" class="fulfillment-retry-btn" @click="load(false)">重新加载</button>
    </div>

    <!-- Merchant real trade orders view -->
    <template v-if="isMerchantOrderPage">
      <div class="workspace-form fulfillment-toolbar">
        <div class="field-group">
          <label for="order-search-input">搜索订单或商品</label>
          <input
            id="order-search-input"
            v-model="searchKeyword"
            type="search"
            placeholder="输入商品名称、状态或单号"
            @input="onFilterChange"
          />
        </div>
        <button v-if="searchKeyword" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
      </div>

      <div class="ops-card fulfillment-card">
        <header class="fulfillment-card-head">
          <h4>真实交易子订单</h4>
          <span class="status-badge tone-info" data-testid="merchant-order-total">{{ merchantOrderTotal }} 单</span>
        </header>
        <div v-if="!loading && !pagedRows.length" class="fulfillment-empty" data-testid="empty-state">
          <p>{{ hasActiveFilters ? '没有符合筛选条件的交易订单' : '暂无交易订单' }}</p>
          <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
        </div>
        <el-table v-else :data="pagedRows" class="workspace-table" empty-text="暂无交易订单">
          <el-table-column label="商家店铺" min-width="150">
            <template #default="{ row }">{{ merchantDisplayName(row) }}</template>
          </el-table-column>
          <el-table-column label="商品明细" min-width="220">
            <template #default="{ row }">{{ orderItemSummary(row.items) }}</template>
          </el-table-column>
          <el-table-column label="实付金额" width="120" align="right">
            <template #default="{ row }">
              <strong class="mono">{{ formatCny(row.payableAmount) }}</strong>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="140" align="center">
            <template #default="{ row }">
              <span
                class="status-badge"
                :class="`tone-${getOrderStatusMeta(row.status).tone}`"
              >
                <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getOrderStatusMeta(row.status).tone).symbol }}</span>
                {{ getOrderStatusMeta(row.status).label }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="下单时间" width="150">
            <template #default="{ row }">{{ formatAdminTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="110" align="right">
            <template #default="{ row }">
              <button type="button" class="fulfillment-detail-btn" @click="openDetail('order', row)">查看详情</button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </template>

    <!-- Admin/OPS or Merchant Fulfillment Action Queues -->
    <template v-else-if="isOrdersPage && !isAftersalePage">
      <section class="fulfillment-kpi-strip" aria-label="履约队列统计">
        <article class="fulfillment-kpi tone-info">
          <small>待拣货（PICKING）</small>
          <strong data-testid="picking-count">{{ pickingCount }}</strong>
          <span>正常拣货中，不计入缺货阻断</span>
        </article>
        <article class="fulfillment-kpi tone-warning">
          <small>待发货（部分已发）</small>
          <strong data-testid="toship-count">{{ toShipCount }}</strong>
          <span>仍有剩余订单项待出库</span>
        </article>
        <article class="fulfillment-kpi tone-danger">
          <small>缺货阻断（STOCKOUT_BLOCKED）</small>
          <strong data-testid="stockout-count">{{ stockoutCount }}</strong>
          <span>仅统计真实缺货阻断单</span>
        </article>
        <article v-if="!isMerchant" class="fulfillment-kpi tone-neutral">
          <small>待仲裁（PENDING）</small>
          <strong data-testid="arbitration-count">{{ pendingArbitrationCount }}</strong>
          <span>平台介入裁决队列</span>
        </article>
      </section>

      <div class="ops-card fulfillment-card">
        <div class="fulfillment-queue-bar" role="tablist" aria-label="履约操作队列">
          <button
            v-for="q in fulfillmentQueues"
            :key="q.key"
            type="button"
            role="tab"
            :aria-selected="fulfillmentQueue === q.key"
            :data-queue="q.key"
            class="queue-tab"
            :class="{ active: fulfillmentQueue === q.key }"
            @click="selectFulfillmentQueue(q.key)"
          >
            <span>{{ q.label }}</span>
            <em class="queue-count" :class="`tone-${q.tone}`">{{ q.count }}</em>
          </button>
        </div>

        <div class="fulfillment-filter-bar">
          <div class="field-group">
            <label for="fulfillment-search-input">关键词搜索</label>
            <input
              id="fulfillment-search-input"
              v-model="searchKeyword"
              type="search"
              placeholder="搜索商家、仓库、物流或单号"
              @input="onFilterChange"
            />
          </div>
          <div v-if="fulfillmentQueue !== 'arbitration'" class="field-group">
            <label for="fulfillment-carrier-select">承运商筛选</label>
            <select id="fulfillment-carrier-select" v-model="carrierFilter" @change="onFilterChange">
              <option value="">全部承运商</option>
              <option v-for="(label, code) in CARRIER_LABELS" :key="code" :value="code">{{ label }}</option>
            </select>
          </div>
          <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
        </div>

        <div v-if="!loading && !pagedRows.length" class="fulfillment-empty" data-testid="empty-state">
          <p>{{ hasActiveFilters ? '当前筛选或队列下暂无履约记录' : '暂无履约单' }}</p>
          <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">重置队列与筛选</button>
        </div>

        <!-- Arbitration sub-queue when Admin clicks 待仲裁 tab -->
        <el-table v-else-if="fulfillmentQueue === 'arbitration'" :data="pagedRows" class="workspace-table" empty-text="暂无待仲裁单">
          <el-table-column label="售后类型" width="120">
            <template #default="{ row }">{{ getAftersaleTypeLabel(row.type) }}</template>
          </el-table-column>
          <el-table-column label="申请原因" min-width="200">
            <template #default="{ row }">{{ row.reason || '—' }}</template>
          </el-table-column>
          <el-table-column label="申请金额" width="120" align="right">
            <template #default="{ row }">{{ formatCny(row.requestedAmount) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="130" align="center">
            <template #default="{ row }">
              <span class="status-badge" :class="`tone-${getArbitrationStatusMeta(row.status).tone}`">
                <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getArbitrationStatusMeta(row.status).tone).symbol }}</span>
                {{ getArbitrationStatusMeta(row.status).label }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="180" align="right">
            <template #default="{ row }">
              <button type="button" class="fulfillment-detail-btn" @click="openDetail('arbitration', row)">查看详情</button>
              <button v-if="row.status === 'PENDING'" type="button" class="fulfillment-intervene" @click="openArbModal(row)">裁决</button>
            </template>
          </el-table-column>
        </el-table>

        <!-- Primary Fulfillment table: human-readable business names -->
        <el-table v-else :data="pagedRows" class="workspace-table" empty-text="暂无履约单">
          <el-table-column label="履约摘要" min-width="200">
            <template #default="{ row }">
              <strong class="biz-title">{{ fulfillmentSummary(row) }}</strong>
            </template>
          </el-table-column>
          <el-table-column label="所属店铺 / 商家" min-width="150">
            <template #default="{ row }">{{ merchantDisplayName(row) }}</template>
          </el-table-column>
          <el-table-column label="履约仓库" min-width="150">
            <template #default="{ row }">{{ warehouseDisplayName(row) }}</template>
          </el-table-column>
          <el-table-column label="当前状态" width="140" align="center">
            <template #default="{ row }">
              <span
                class="status-badge"
                :class="`tone-${getFulfillmentStatusMeta(row.status).tone}`"
              >
                <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getFulfillmentStatusMeta(row.status).tone).symbol }}</span>
                {{ getFulfillmentStatusMeta(row.status).label }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="承运物流" width="120">
            <template #default="{ row }">{{ getCarrierLabel(row.carrierCode) }}</template>
          </el-table-column>
          <el-table-column label="创建时间" width="130">
            <template #default="{ row }">{{ formatAdminTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="210" align="right">
            <template #default="{ row }">
              <div class="row-actions">
                <button type="button" class="fulfillment-detail-btn" @click="openDetail('fulfillment', row)">查看详情</button>
                <button
                  v-if="canShipFulfillment(row)"
                  type="button"
                  class="fulfillment-intervene"
                  @click="openIntervene(row)"
                >
                  {{ isMerchant ? '拆单发货' : '强制拆单发货' }}
                </button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </template>

    <!-- Aftersale / Arbitration View -->
    <template v-else>
      <div class="ops-card fulfillment-card">
        <template v-if="isMerchant">
          <div class="fulfillment-queue-bar" role="tablist" aria-label="售后处理队列">
            <button
              v-for="q in aftersaleQueues"
              :key="q.key"
              type="button"
              role="tab"
              :aria-selected="aftersaleQueue === q.key"
              :data-queue="q.key"
              class="queue-tab"
              :class="{ active: aftersaleQueue === q.key }"
              @click="selectAftersaleQueue(q.key)"
            >
              <span>{{ q.label }}</span>
              <em class="queue-count" :class="`tone-${q.tone}`">{{ q.count }}</em>
            </button>
          </div>

          <div class="fulfillment-filter-bar">
            <div class="field-group">
              <label for="aftersale-search-input">关键词搜索</label>
              <input
                id="aftersale-search-input"
                v-model="searchKeyword"
                type="search"
                placeholder="搜索商品、售后原因或单号"
                @input="onFilterChange"
              />
            </div>
            <div class="field-group">
              <label for="aftersale-type-select">售后类型</label>
              <select id="aftersale-type-select" v-model="aftersaleTypeFilter" @change="onFilterChange">
                <option value="">全部类型</option>
                <option value="REFUND_ONLY">仅退款</option>
                <option value="RETURN_REFUND">退货退款</option>
                <option value="EXCHANGE">换货</option>
                <option value="REPAIR">维修</option>
              </select>
            </div>
            <div class="field-group">
              <label for="aftersale-approve-amount">审核金额覆盖（可选）</label>
              <el-input-number
                id="aftersale-approve-amount"
                :model-value="approveAmount ?? undefined" @update:model-value="approveAmount = $event ?? null"
                :min="0"
                :step="0.01"
                controls-position="right"
                size="small"
              />
            </div>
            <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
          </div>

          <div v-if="!loading && !pagedRows.length" class="fulfillment-empty" data-testid="empty-state">
            <p>{{ hasActiveFilters ? '当前筛选下暂无售后工单' : '暂无售后工单' }}</p>
            <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
          </div>
          <el-table v-else :data="pagedRows" class="workspace-table" empty-text="暂无售后单">
            <el-table-column label="售后类型" width="110">
              <template #default="{ row }">{{ getAftersaleTypeLabel(row.type) }}</template>
            </el-table-column>
            <el-table-column label="商品与售后原因" min-width="200">
              <template #default="{ row }">{{ row.title || row.reason || '售后申请' }}</template>
            </el-table-column>
            <el-table-column label="当前状态" width="140" align="center">
              <template #default="{ row }">
                <span class="status-badge" :class="`tone-${getAftersaleStatusMeta(row.status).tone}`">
                  <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getAftersaleStatusMeta(row.status).tone).symbol }}</span>
                  {{ getAftersaleStatusMeta(row.status).label }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="申请金额" width="120" align="right">
              <template #default="{ row }">{{ formatCny(row.requestedAmount) }}</template>
            </el-table-column>
            <el-table-column label="审核金额" width="120" align="right">
              <template #default="{ row }">{{ formatCny(row.approvedAmount) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="230" align="right">
              <template #default="{ row }">
                <div class="row-actions">
                  <button type="button" class="fulfillment-detail-btn" @click="openDetail('aftersale', row)">查看详情</button>
                  <el-button v-if="row.status === 'APPLIED'" type="primary" link @click="requestApproveConfirm(row)">通过</el-button>
                  <el-button v-if="row.status === 'APPLIED'" type="danger" link @click="openRejectModal(row)">驳回</el-button>
                  <el-button v-if="row.status === 'RETURNING'" type="warning" link @click="requestReceiveConfirm(row)">仓审入库</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </template>

        <!-- Admin/OPS Arbitration Queue -->
        <template v-else>
          <div class="fulfillment-queue-bar" role="tablist" aria-label="平台仲裁队列">
            <button
              v-for="q in arbitrationQueues"
              :key="q.key"
              type="button"
              role="tab"
              :aria-selected="arbitrationQueue === q.key"
              :data-queue="q.key"
              class="queue-tab"
              :class="{ active: arbitrationQueue === q.key }"
              @click="selectArbitrationQueue(q.key)"
            >
              <span>{{ q.label }}</span>
              <em class="queue-count" :class="`tone-${q.tone}`">{{ q.count }}</em>
            </button>
          </div>

          <div class="fulfillment-filter-bar">
            <div class="field-group">
              <label for="arb-search-input">关键词搜索</label>
              <input
                id="arb-search-input"
                v-model="searchKeyword"
                type="search"
                placeholder="搜索仲裁原因、售后单号或订单号"
                @input="onFilterChange"
              />
            </div>
            <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
          </div>

          <div v-if="!loading && !pagedRows.length" class="fulfillment-empty" data-testid="empty-state">
            <p>{{ hasActiveFilters ? '当前筛选下暂无仲裁单' : '暂无仲裁记录' }}</p>
            <button v-if="hasActiveFilters" type="button" class="fulfillment-reset-btn" @click="resetFilters">清空筛选</button>
          </div>
          <el-table v-else :data="pagedRows" class="workspace-table" empty-text="暂无仲裁记录">
            <el-table-column label="售后类型" width="110">
              <template #default="{ row }">{{ getAftersaleTypeLabel(row.type) }}</template>
            </el-table-column>
            <el-table-column label="仲裁原因" min-width="210">
              <template #default="{ row }">{{ row.reason || '—' }}</template>
            </el-table-column>
            <el-table-column label="仲裁状态" width="130" align="center">
              <template #default="{ row }">
                <span class="status-badge" :class="`tone-${getArbitrationStatusMeta(row.status).tone}`">
                  <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getArbitrationStatusMeta(row.status).tone).symbol }}</span>
                  {{ getArbitrationStatusMeta(row.status).label }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="售后状态" width="130" align="center">
              <template #default="{ row }">{{ getAftersaleStatusMeta(row.aftersaleStatus).label }}</template>
            </el-table-column>
            <el-table-column label="申请金额" width="120" align="right">
              <template #default="{ row }">{{ formatCny(row.requestedAmount) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="180" align="right">
              <template #default="{ row }">
                <div class="row-actions">
                  <button type="button" class="fulfillment-detail-btn" @click="openDetail('arbitration', row)">查看详情</button>
                  <button v-if="row.status === 'PENDING'" type="button" class="fulfillment-intervene" @click="openArbModal(row)">裁决</button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </template>
      </div>
    </template>

    <!-- Pagination footer -->
    <nav v-if="showPagination" class="fulfillment-pagination" aria-label="列表分页">
      <span data-testid="pagination-summary">第 {{ currentPage }} / {{ totalPages }} 页 · 共 {{ totalDisplayCount }} 条</span>
      <div class="pagination-btns">
        <button type="button" data-testid="pagination-prev" :disabled="currentPage <= 1" @click="goToPage(currentPage - 1)">上一页</button>
        <button type="button" data-testid="pagination-next" :disabled="currentPage >= totalPages" @click="goToPage(currentPage + 1)">下一页</button>
      </div>
    </nav>

    <!-- Detail View Dialog: internal IDs & technical codes -->
    <el-dialog v-model="detailOpen" title="业务与内部编码详情" width="600px">
      <div v-if="detailRecord" class="detail-grid" v-loading="detailLoading">
        <template v-if="detailKind === 'fulfillment'">
          <dl class="detail-kv">
            <dt>履约单号</dt><dd class="mono">{{ detailRecord.fulfillmentNo }}</dd>
            <dt>关联总订单号</dt><dd class="mono">{{ detailRecord.orderNo }}</dd>
            <dt>所属商家</dt><dd>{{ merchantDisplayName(detailRecord) }} <span class="mono">(ID: {{ detailRecord.merchantId ?? '—' }})</span></dd>
            <dt>履约仓库</dt><dd>{{ warehouseDisplayName(detailRecord) }} <span class="mono">(ID: {{ detailRecord.warehouseId ?? '—' }})</span></dd>
            <dt>用户 ID</dt><dd class="mono">{{ detailRecord.userId ?? '—' }}</dd>
            <dt>当前状态</dt><dd>{{ getFulfillmentStatusMeta(detailRecord.status).label }} ({{ detailRecord.status }})</dd>
            <dt>创建时间</dt><dd class="mono">{{ formatDateTime(detailRecord.createdAt) }}</dd>
          </dl>
          <div v-if="detailRecord.items?.length" class="detail-sub">
            <h4>履约订单项</h4>
            <ul>
              <li v-for="item in detailRecord.items" :key="item.orderItemId" class="mono">
                orderItemId={{ item.orderItemId }} · skuId={{ item.skuId }} · 应发 {{ item.quantity }} / 已发 {{ item.shippedQty ?? 0 }}
              </li>
            </ul>
          </div>
          <div v-if="detailRecord.packages?.length" class="detail-sub">
            <h4>包裹与物流追踪</h4>
            <ul>
              <li v-for="pkg in detailRecord.packages" :key="pkg.packageNo" class="mono">
                {{ pkg.packageNo }} · {{ getCarrierLabel(pkg.carrierCode) }} · {{ pkg.trackingNo }} ({{ pkg.status }})
              </li>
            </ul>
          </div>
        </template>

        <template v-else-if="detailKind === 'order'">
          <dl class="detail-kv">
            <dt>商家子订单号</dt><dd class="mono">{{ detailRecord.subOrderNo }}</dd>
            <dt>总订单号</dt><dd class="mono">{{ detailRecord.orderNo }}</dd>
            <dt>商家</dt><dd>{{ merchantDisplayName(detailRecord) }}</dd>
            <dt>订单状态</dt><dd>{{ getOrderStatusMeta(detailRecord.status).label }} ({{ detailRecord.status }})</dd>
            <dt>实付金额</dt><dd class="mono">{{ formatCny(detailRecord.payableAmount) }}</dd>
            <dt>下单时间</dt><dd class="mono">{{ formatDateTime(detailRecord.createdAt) }}</dd>
          </dl>
        </template>

        <template v-else-if="detailKind === 'aftersale'">
          <MerchantWorkflow v-if="isMerchant && detailRecord.workflowStage" :key="detailRecord.aftersaleNo" :detail="detailRecord" @updated="updateWorkflow" />
          <dl class="detail-kv">
            <dt>售后单号</dt><dd class="mono">{{ detailRecord.aftersaleNo }}</dd>
            <dt>关联总订单号</dt><dd class="mono">{{ detailRecord.orderNo }}</dd>
            <dt>订单项 ID</dt><dd class="mono">{{ detailRecord.orderItemId ?? '—' }}</dd>
            <dt>售后类型</dt><dd>{{ getAftersaleTypeLabel(detailRecord.type) }} ({{ detailRecord.type }})</dd>
            <dt>当前状态</dt><dd>{{ getAftersaleStatusMeta(detailRecord.status).label }} ({{ detailRecord.status }})</dd>
            <dt>申请 / 审核金额</dt><dd class="mono">{{ formatCny(detailRecord.requestedAmount) }} / {{ formatCny(detailRecord.approvedAmount) }}</dd>
            <dt>审核说明</dt><dd>{{ detailRecord.approveReason || '—' }}</dd>
            <dt>申请时间</dt><dd class="mono">{{ formatDateTime(detailRecord.createdAt) }}</dd>
          </dl>
        </template>

        <template v-else>
          <dl class="detail-kv">
            <dt>仲裁 ID</dt><dd class="mono">#{{ detailRecord.id }}</dd>
            <dt>售后单号</dt><dd class="mono">{{ detailRecord.aftersaleNo }}</dd>
            <dt>总订单号</dt><dd class="mono">{{ detailRecord.orderNo }}</dd>
            <dt>售后类型</dt><dd>{{ getAftersaleTypeLabel(detailRecord.type) }} ({{ detailRecord.type }})</dd>
            <dt>仲裁状态</dt><dd>{{ getArbitrationStatusMeta(detailRecord.status).label }} ({{ detailRecord.status }})</dd>
            <dt>售后状态</dt><dd>{{ getAftersaleStatusMeta(detailRecord.aftersaleStatus).label }} ({{ detailRecord.aftersaleStatus }})</dd>
            <dt>申请原因</dt><dd>{{ detailRecord.reason || '—' }}</dd>
            <dt>裁决结果</dt><dd>{{ detailRecord.decision ? getArbitrationStatusMeta(detailRecord.decision).label : '待裁决' }} {{ detailRecord.decisionReason ? `· ${detailRecord.decisionReason}` : '' }}</dd>
          </dl>
        </template>
      </div>
      <template #footer>
        <el-button @click="detailOpen = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- Force split ship dialog -->
    <el-dialog v-model="shipDialog" :title="isMerchant ? '拆单发货' : '强制拆单发货'" width="560px">
      <p class="fulfillment-dialog-hint">
        履约单 <strong class="mono">{{ shipForm.fulfillmentNo }}</strong>
        （{{ warehouseDisplayName(selectedFulfillment || {}) }}）· 将按指定订单项数量拆分发货。
      </p>
      <el-form label-position="top">
        <el-form-item label="承运商">
          <el-select v-model="shipForm.carrierCode" style="width:100%">
            <el-option v-for="(label, code) in CARRIER_LABELS" :key="code" :label="label" :value="code" />
          </el-select>
        </el-form-item>
        <el-form-item label="物流单号">
          <el-input v-model="shipForm.trackingNo" placeholder="请输入运单号" />
        </el-form-item>
        <el-form-item label="订单项">
          <el-select v-model="shipForm.orderItemId" style="width:100%">
            <el-option
              v-for="item in selectedFulfillment?.items || []"
              :key="item.orderItemId"
              :label="`项 ${item.orderItemId} · SKU ${item.skuId} · 可发 ${Math.max(0, (item.quantity || 0) - (item.shippedQty || 0))}`"
              :value="item.orderItemId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="发货数量">
          <el-input-number v-model="shipForm.quantity" :min="1" controls-position="right" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="shipDialog = false">取消</el-button>
        <el-button type="primary" :disabled="!shipForm.trackingNo.trim()" @click="requestForceSplitShipConfirm">
          下一步：确认发货
        </el-button>
      </template>
    </el-dialog>

    <!-- Reject reason dialog -->
    <el-dialog v-model="rejectDialog" title="驳回售后申请" width="480px">
      <p class="fulfillment-dialog-hint">
        目标对象：<strong>售后单 {{ rejectTarget?.aftersaleNo }}</strong>（订单 {{ rejectTarget?.orderNo }}）
      </p>
      <div class="field-group">
        <label for="reject-reason-input">驳回原因（必填）</label>
        <input
          id="reject-reason-input"
          v-model="rejectReason"
          type="text"
          placeholder="请输入明确的驳回原因，例如：商品已超退换时效"
        />
      </div>
      <template #footer>
        <el-button @click="rejectDialog = false">取消</el-button>
        <el-button type="danger" :disabled="!rejectReason.trim()" @click="requestRejectConfirm">下一步：确认驳回</el-button>
      </template>
    </el-dialog>

    <!-- Arbitration decision dialog -->
    <el-dialog v-model="arbDialog" title="提交仲裁裁决" width="500px">
      <p class="fulfillment-dialog-hint">
        目标对象：<strong>仲裁单 #{{ arbTarget?.id }}</strong>（售后单 {{ arbTarget?.aftersaleNo }} · 订单 {{ arbTarget?.orderNo }}）
      </p>
      <div class="arb-dialog-fields">
        <div class="field-group">
          <label for="arb-decision-select">裁决结论</label>
          <select id="arb-decision-select" v-model="arbDecision">
            <option value="APPROVED">支持用户（推进退款/完成闭环）</option>
            <option value="REJECTED">驳回诉求（维持商家驳回）</option>
          </select>
        </div>
        <div class="field-group">
          <label for="arb-reason-input">裁决理由（必填）</label>
          <input id="arb-reason-input" v-model="arbReason" type="text" placeholder="请输入裁决依据" />
        </div>
      </div>
      <template #footer>
        <el-button @click="arbDialog = false">取消</el-button>
        <el-button type="primary" :disabled="!arbReason.trim()" @click="requestArbitrationConfirm">下一步：确认裁决</el-button>
      </template>
    </el-dialog>

    <!-- Explicit Dangerous Action Confirmation Modal -->
    <div
      v-if="confirmState.open"
      class="fulfillment-confirm-backdrop"
      role="alertdialog"
      aria-modal="true"
      aria-labelledby="confirm-dialog-title"
      data-testid="confirm-dialog"
    >
      <div class="fulfillment-confirm-box">
        <h3 id="confirm-dialog-title">{{ confirmState.title }}</h3>
        <p class="confirm-target">
          <strong>操作对象：</strong>{{ confirmState.targetLabel }}
        </p>
        <p class="confirm-outcome">
          <strong>预期结果：</strong>{{ confirmState.outcomeText }}
        </p>
        <div class="confirm-actions">
          <button type="button" class="confirm-cancel-btn" :disabled="confirmState.busy" @click="confirmState.open = false">
            取消
          </button>
          <button
            type="button"
            class="confirm-submit-btn"
            :class="{ danger: confirmState.danger }"
            :disabled="confirmState.busy"
            data-testid="confirm-submit-btn"
            @click="executeConfirmedAction"
          >
            {{ confirmState.busy ? '执行中…' : confirmState.confirmLabel }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
