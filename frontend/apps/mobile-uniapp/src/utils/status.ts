import {
  AFTERSALE_STATUS_META,
  getAftersaleStatusMeta,
  getAftersaleTypeLabel,
  getOrderStatusMeta
} from '@geek-mall/business-enums'
import { formatCny as sharedFormatCny, toFiniteNumber } from '@geek-mall/shared-utils'

export const CLOSED_AFTERSALE_STATUSES = new Set(
  Object.values(AFTERSALE_STATUS_META)
    .filter(meta => meta.isClosed)
    .map(meta => meta.code)
)

export function formatOrderStatus(status?: string | null): string {
  const code = String(status ?? '').trim().toUpperCase()
  if (!code) return '未知状态'
  if (code === 'CREATED') return getOrderStatusMeta('PENDING_PAYMENT').label
  return getOrderStatusMeta(code).label
}

export function formatAftersaleType(type?: string | null): string {
  if (!type) return '售后'
  return getAftersaleTypeLabel(type)
}

export function formatAftersaleStatus(status?: string | null): string {
  if (!status) return '未知状态'
  return getAftersaleStatusMeta(status).mallLabel
}

export function formatCny(value: unknown): string {
  const num = toFiniteNumber(value)
  if (num === null) return '—'
  const hasDecimals = Math.abs(num % 1) > 1e-9
  return sharedFormatCny(num, {
    minimumFractionDigits: hasDecimals ? 2 : 0,
    maximumFractionDigits: 2
  })
}

export function computeProratedAmount(qty: number, remainingQty: number, remainingAmount: number): number {
  if (remainingQty <= 0 || remainingAmount <= 0) return 0
  const safeQty = Math.min(Math.max(1, Math.floor(qty || 1)), remainingQty)
  if (safeQty >= remainingQty) {
    return Math.round(remainingAmount * 100) / 100
  }
  const remainingCents = Math.round(remainingAmount * 100)
  return Math.floor((remainingCents * safeQty) / remainingQty) / 100
}
