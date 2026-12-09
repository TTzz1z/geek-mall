export type StatusTone = 'info' | 'success' | 'warning' | 'danger' | 'neutral'

export const CLIENT_TYPE = ['MALL_WEB', 'ADMIN_WEB', 'MOBILE_H5', 'WECHAT_MINI', 'OPS_SCREEN'] as const
export type ClientType = (typeof CLIENT_TYPE)[number]

export const ORDER_STATUS = {
  RESERVING: '锁定库存中',
  RESERVATION_RETRY: '库存确认中',
  PENDING_PAYMENT: '待支付',
  PAID: '已支付',
  PARTIAL_SHIPPED: '部分发货',
  SHIPPED: '已发货',
  COMPLETED: '已完成',
  CANCELLED: '已取消'
} as const

export interface StatusMeta {
  code: string
  label: string
  tone: StatusTone
  description?: string
}

export interface FulfillmentStatusMeta extends StatusMeta {
  isStockout: boolean
  queue: 'picking' | 'stockout' | 'shipping' | 'shipped' | 'completed' | 'closed' | 'other'
}

export interface AftersaleStatusMeta extends StatusMeta {
  mallLabel: string
  isClosed: boolean
}

export const FULFILLMENT_STATUS_META: Record<string, FulfillmentStatusMeta> = {
  PICKING: {
    code: 'PICKING',
    label: '待拣货',
    tone: 'info',
    isStockout: false,
    queue: 'picking',
    description: '仓库待拣货出库'
  },
  STOCKOUT_BLOCKED: {
    code: 'STOCKOUT_BLOCKED',
    label: '缺货阻断',
    tone: 'danger',
    isStockout: true,
    queue: 'stockout',
    description: '库存不足导致履约阻断'
  },
  PARTIAL_SHIPPED: {
    code: 'PARTIAL_SHIPPED',
    label: '部分发货',
    tone: 'warning',
    isStockout: false,
    queue: 'shipping',
    description: '已拆单发出部分商品，仍有待发订单项'
  },
  SHIPPED: {
    code: 'SHIPPED',
    label: '已发货',
    tone: 'success',
    isStockout: false,
    queue: 'shipped',
    description: '包裹已全部发出'
  },
  COMPLETED: {
    code: 'COMPLETED',
    label: '已完成',
    tone: 'success',
    isStockout: false,
    queue: 'completed',
    description: '履约签收完成'
  },
  CANCELLED: {
    code: 'CANCELLED',
    label: '已取消',
    tone: 'neutral',
    isStockout: false,
    queue: 'closed',
    description: '履约单已取消'
  }
}

export const ORDER_STATUS_META: Record<string, StatusMeta> = {
  RESERVING: { code: 'RESERVING', label: '锁定库存中', tone: 'info' },
  RESERVATION_RETRY: { code: 'RESERVATION_RETRY', label: '库存确认中', tone: 'warning' },
  PENDING_PAYMENT: { code: 'PENDING_PAYMENT', label: '待支付', tone: 'warning' },
  PAID: { code: 'PAID', label: '已支付', tone: 'info' },
  PARTIAL_SHIPPED: { code: 'PARTIAL_SHIPPED', label: '部分发货', tone: 'warning' },
  SHIPPED: { code: 'SHIPPED', label: '已发货', tone: 'success' },
  COMPLETED: { code: 'COMPLETED', label: '已完成', tone: 'success' },
  CANCELLED: { code: 'CANCELLED', label: '已取消', tone: 'neutral' }
}

export const AFTERSALE_TYPE_LABELS: Record<string, string> = {
  REFUND_ONLY: '仅退款',
  RETURN_REFUND: '退货退款',
  EXCHANGE: '换货',
  REPAIR: '维修'
}

export const AFTERSALE_STATUS_META: Record<string, AftersaleStatusMeta> = {
  APPLIED: { code: 'APPLIED', label: '待审核', mallLabel: '已申请（待审核）', tone: 'warning', isClosed: false },
  APPROVED: { code: 'APPROVED', label: '已同意', mallLabel: '商家已同意', tone: 'info', isClosed: false },
  RETURNING: { code: 'RETURNING', label: '回寄待入库', mallLabel: '买家回寄中', tone: 'info', isClosed: false },
  RECEIVED: { code: 'RECEIVED', label: '仓库已收货', mallLabel: '仓库已收货', tone: 'info', isClosed: false },
  REFUNDING: { code: 'REFUNDING', label: '退款处理中', mallLabel: '模拟退款中', tone: 'info', isClosed: false },
  EXCHANGING: { code: 'EXCHANGING', label: '换货处理中', mallLabel: '换货演示中', tone: 'info', isClosed: false },
  REPAIRING: { code: 'REPAIRING', label: '维修处理中', mallLabel: '维修演示中', tone: 'info', isClosed: false },
  ARBITRATING: { code: 'ARBITRATING', label: '待仲裁', mallLabel: '平台仲裁中', tone: 'warning', isClosed: false },
  COMPLETED: { code: 'COMPLETED', label: '已完成', mallLabel: '已完成（已关闭）', tone: 'success', isClosed: true },
  CANCELLED: { code: 'CANCELLED', label: '已取消', mallLabel: '已取消（已关闭）', tone: 'neutral', isClosed: true },
  REJECTED: { code: 'REJECTED', label: '已驳回', mallLabel: '已驳回（已关闭）', tone: 'danger', isClosed: true }
}

export const ARBITRATION_STATUS_META: Record<string, StatusMeta> = {
  PENDING: { code: 'PENDING', label: '待裁决', tone: 'warning' },
  DECIDED: { code: 'DECIDED', label: '已裁决', tone: 'success' },
  APPROVED: { code: 'APPROVED', label: '支持用户', tone: 'success' },
  REJECTED: { code: 'REJECTED', label: '驳回诉求', tone: 'danger' }
}

export const COMMON_STATUS_META: Record<string, StatusMeta> = {
  ENABLED: { code: 'ENABLED', label: '已启用', tone: 'success' },
  DISABLED: { code: 'DISABLED', label: '已停用', tone: 'neutral' },
  PENDING: { code: 'PENDING', label: '待处理', tone: 'warning' },
  PENDING_REVIEW: { code: 'PENDING_REVIEW', label: '审核中', tone: 'info' },
  REVIEWING: { code: 'REVIEWING', label: '审核中', tone: 'info' },
  CONFIRMED: { code: 'CONFIRMED', label: '已确认', tone: 'success' },
  APPROVED: { code: 'APPROVED', label: '已通过', tone: 'success' },
  REJECTED: { code: 'REJECTED', label: '已驳回', tone: 'danger' },
  ON_SALE: { code: 'ON_SALE', label: '在售', tone: 'success' },
  OFF_SALE: { code: 'OFF_SALE', label: '下架', tone: 'neutral' },
  DRAFT: { code: 'DRAFT', label: '草稿', tone: 'warning' },
  PUBLISHED: { code: 'PUBLISHED', label: '已发布', tone: 'success' },
  ARCHIVED: { code: 'ARCHIVED', label: '已下线', tone: 'neutral' },
  SUCCESS: { code: 'SUCCESS', label: '成功', tone: 'success' },
  FAILED: { code: 'FAILED', label: '失败', tone: 'danger' },
  RUNNING: { code: 'RUNNING', label: '进行中', tone: 'success' },
  PAUSED: { code: 'PAUSED', label: '已暂停', tone: 'warning' },
  LIVE: { code: 'LIVE', label: '实时聚合', tone: 'success' },
  SEED: { code: 'SEED', label: '演示基线', tone: 'info' },
  EMPTY: { code: 'EMPTY', label: '暂无实时成交', tone: 'warning' }
}

export const CARRIER_LABELS: Record<string, string> = {
  SF: '顺丰速运',
  YTO: '圆通速递',
  ZTO: '中通快递',
  YD: '韵达快递',
  JD: '京东物流'
}

function normalizeCode(status?: string | null): string {
  return String(status ?? '').trim().toUpperCase()
}

export function getFulfillmentStatusMeta(status?: string | null): FulfillmentStatusMeta {
  const code = normalizeCode(status)
  if (!code) {
    return { code: '', label: '—', tone: 'neutral', isStockout: false, queue: 'other' }
  }
  return (
    FULFILLMENT_STATUS_META[code] ?? {
      code,
      label: code,
      tone: 'neutral',
      isStockout: false,
      queue: 'other'
    }
  )
}

export function countStockoutBlocked(rows: ReadonlyArray<{ status?: string | null }> | null | undefined): number {
  if (!rows?.length) return 0
  let count = 0
  for (const row of rows) {
    if (getFulfillmentStatusMeta(row?.status).isStockout) {
      count += 1
    }
  }
  return count
}

export function getOrderStatusMeta(status?: string | null): StatusMeta {
  const code = normalizeCode(status)
  if (!code) return { code: '', label: '—', tone: 'neutral' }
  return ORDER_STATUS_META[code] ?? { code, label: code, tone: 'neutral' }
}

export function getAftersaleStatusMeta(status?: string | null): AftersaleStatusMeta {
  const code = normalizeCode(status)
  if (!code) return { code: '', label: '—', mallLabel: '—', tone: 'neutral', isClosed: false }
  return (
    AFTERSALE_STATUS_META[code] ?? {
      code,
      label: code,
      mallLabel: code,
      tone: 'neutral',
      isClosed: false
    }
  )
}

export function getAftersaleTypeLabel(type?: string | null): string {
  const code = normalizeCode(type)
  if (!code) return '—'
  return AFTERSALE_TYPE_LABELS[code] ?? code
}

export function getArbitrationStatusMeta(status?: string | null): StatusMeta {
  const code = normalizeCode(status)
  if (!code) return { code: '', label: '—', tone: 'neutral' }
  return ARBITRATION_STATUS_META[code] ?? { code, label: code, tone: 'neutral' }
}

export function getCommonStatusMeta(status?: string | null): StatusMeta {
  const code = normalizeCode(status)
  if (!code) return { code: '', label: '—', tone: 'neutral' }
  return (
    COMMON_STATUS_META[code] ??
    FULFILLMENT_STATUS_META[code] ??
    AFTERSALE_STATUS_META[code] ??
    ORDER_STATUS_META[code] ?? { code, label: code, tone: 'neutral' }
  )
}

export function getCarrierLabel(code?: string | null, defaultLabel = '顺丰速运'): string {
  const normalized = normalizeCode(code)
  if (!normalized) return defaultLabel
  return CARRIER_LABELS[normalized] ?? normalized
}
