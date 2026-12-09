export const DEFAULT_TIME_ZONE = 'Asia/Shanghai'
export { ANALYTICS_SESSION_HEADER, createAnalyticsSession, newUuid } from './analytics'
export type { CheckoutAttribution } from './analytics'
export { aftersaleTimeline, invoiceStatusLabel } from './round-two'

export const currency = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
export const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

export interface FormatCnyOptions {
  fallback?: string
  minimumFractionDigits?: number
  maximumFractionDigits?: number
  withSymbol?: boolean
}

export function toFiniteNumber(value: unknown): number | null {
  if (value === null || value === undefined || value === '') return null
  const num = Number(value)
  return Number.isFinite(num) ? num : null
}

export function formatCny(value: unknown, options: FormatCnyOptions = {}): string {
  const {
    fallback = '—',
    minimumFractionDigits = 2,
    maximumFractionDigits = 2,
    withSymbol = true
  } = options
  const num = toFiniteNumber(value)
  if (num === null) return fallback
  const formatted = num.toLocaleString('zh-CN', {
    minimumFractionDigits,
    maximumFractionDigits
  })
  return withSymbol ? `¥${formatted}` : formatted
}

export function formatNumber(
  value: unknown,
  options: { fallback?: string; maximumFractionDigits?: number } = {}
): string {
  const { fallback = '—', maximumFractionDigits = 0 } = options
  const num = toFiniteNumber(value)
  if (num === null) return fallback
  return num.toLocaleString('zh-CN', { maximumFractionDigits })
}

export interface FormatDateTimeOptions {
  timeZone?: string
  fallback?: string
  mode?: 'full' | 'short' | 'date' | 'time'
}

export function formatShanghaiDate(input: Date | string | number = new Date(), fallback = '—'): string {
  const d = input instanceof Date ? input : new Date(input)
  if (Number.isNaN(d.getTime())) return fallback
  return new Intl.DateTimeFormat('en-CA', {
    timeZone: DEFAULT_TIME_ZONE,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit'
  }).format(d)
}

export function formatShanghaiClock(input: Date | string | number = new Date(), fallback = '—'): string {
  const d = input instanceof Date ? input : new Date(input)
  if (Number.isNaN(d.getTime())) return fallback
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: DEFAULT_TIME_ZONE,
    hour12: false,
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit'
  }).format(d)
}

export function formatDateTime(value: unknown, options: FormatDateTimeOptions = {}): string {
  const { timeZone = DEFAULT_TIME_ZONE, fallback = '—', mode = 'full' } = options
  if (value === null || value === undefined || value === '') return fallback
  const d = value instanceof Date ? value : new Date(String(value))
  if (Number.isNaN(d.getTime())) return String(value)

  if (mode === 'date') {
    return new Intl.DateTimeFormat('en-CA', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit'
    }).format(d)
  }

  if (mode === 'time') {
    return new Intl.DateTimeFormat('zh-CN', {
      timeZone,
      hour12: false,
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit'
    }).format(d)
  }

  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false
  }).formatToParts(d)
  const get = (type: Intl.DateTimeFormatPartTypes) => parts.find((p) => p.type === type)?.value ?? ''
  if (mode === 'short') {
    return `${get('month')}-${get('day')} ${get('hour')}:${get('minute')}`
  }
  return `${get('year')}-${get('month')}-${get('day')} ${get('hour')}:${get('minute')}:${get('second')}`
}

export function safeStateLabel(
  code: unknown,
  dictionary?: Readonly<Record<string, string>>,
  fallback = '—'
): string {
  if (code === null || code === undefined) return fallback
  const raw = String(code).trim()
  if (!raw) return fallback
  if (!dictionary) return raw
  return dictionary[raw] ?? dictionary[raw.toUpperCase()] ?? raw
}
