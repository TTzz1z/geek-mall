import {
  CARRIER_LABELS,
  countStockoutBlocked,
  getAftersaleStatusMeta,
  getAftersaleTypeLabel,
  getArbitrationStatusMeta,
  getCarrierLabel,
  getCommonStatusMeta,
  getFulfillmentStatusMeta,
  getOrderStatusMeta,
  type StatusTone
} from '@geek-mall/business-enums'
import { getStatusIconSpec, renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { formatCny, formatDateTime, formatNumber, safeStateLabel } from '@geek-mall/shared-utils'

export type { StatusTone }
export {
  CARRIER_LABELS,
  countStockoutBlocked,
  formatCny,
  formatDateTime,
  formatNumber,
  getAftersaleStatusMeta,
  getAftersaleTypeLabel,
  getArbitrationStatusMeta,
  getCarrierLabel,
  getFulfillmentStatusMeta,
  getOrderStatusMeta,
  getStatusIconSpec,
  renderStatusBadgeSymbol,
  safeStateLabel
}

/** 后台状态码 → 中文展示 */
export function statusLabel(code?: string | null): string {
  return getCommonStatusMeta(code).label
}

export function statusTone(code?: string | null): StatusTone {
  return getCommonStatusMeta(code).tone
}

export function statusIcon(code?: string | null) {
  return getStatusIconSpec(statusTone(code))
}

export function formatAdminTime(value?: string | null): string {
  return formatDateTime(value, { mode: 'short' })
}
