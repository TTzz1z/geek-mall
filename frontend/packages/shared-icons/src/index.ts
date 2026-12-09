export const ICON_SIZE = { small: 18, medium: 22, large: 28 } as const

export type StatusCueTone = 'info' | 'success' | 'warning' | 'danger' | 'neutral'

export interface StatusIconSpec {
  tone: StatusCueTone
  symbol: string
  glyph: string
  ariaLabel: string
  viewBox: string
  svgPath: string
}

export const STATUS_ICONS: Record<StatusCueTone, StatusIconSpec> = {
  info: {
    tone: 'info',
    symbol: 'ℹ',
    glyph: 'i',
    ariaLabel: '信息提示',
    viewBox: '0 0 16 16',
    svgPath: 'M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm0 3a.85.85 0 1 1 0 1.7.85.85 0 0 1 0-1.7Zm1 7H7v-1h.5V8H7V7h1.5v3.5H9v1Z'
  },
  success: {
    tone: 'success',
    symbol: '✓',
    glyph: '✓',
    ariaLabel: '状态正常',
    viewBox: '0 0 16 16',
    svgPath: 'M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm3.28 5.03-3.75 4a.75.75 0 0 1-1.08.02L4.72 8.85a.75.75 0 1 1 1.06-1.06l1.18 1.18 3.22-3.44a.75.75 0 1 1 1.1 1Z'
  },
  warning: {
    tone: 'warning',
    symbol: '▲',
    glyph: '!',
    ariaLabel: '预警提醒',
    viewBox: '0 0 16 16',
    svgPath: 'M7.35 2.13a.75.75 0 0 1 1.3 0l5.5 9.75A.75.75 0 0 1 13.5 13h-11a.75.75 0 0 1-.65-1.12l5.5-9.75ZM8 5.75a.65.65 0 0 0-.65.65v2.7a.65.65 0 0 0 1.3 0V6.4A.65.65 0 0 0 8 5.75Zm0 5.75a.8.8 0 1 0 0-1.6.8.8 0 0 0 0 1.6Z'
  },
  danger: {
    tone: 'danger',
    symbol: '✖',
    glyph: '!',
    ariaLabel: '异常阻断',
    viewBox: '0 0 16 16',
    svgPath: 'M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm2.47 4.03a.75.75 0 0 1 0 1.06L9.06 8l1.41 1.41a.75.75 0 1 1-1.06 1.06L8 9.06l-1.41 1.41a.75.75 0 0 1-1.06-1.06L6.94 8 5.53 6.59a.75.75 0 0 1 1.06-1.06L8 6.94l1.41-1.41a.75.75 0 0 1 1.06 0Z'
  },
  neutral: {
    tone: 'neutral',
    symbol: '•',
    glyph: '—',
    ariaLabel: '常规状态',
    viewBox: '0 0 16 16',
    svgPath: 'M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm-2.5 5.75h5a.75.75 0 0 1 0 1.5h-5a.75.75 0 0 1 0-1.5Z'
  }
}

export function normalizeStatusCueTone(tone?: string | null): StatusCueTone {
  const raw = String(tone ?? '').trim().toLowerCase()
  if (raw === 'info' || raw === 'success' || raw === 'warning' || raw === 'danger') {
    return raw
  }
  if (raw === 'warn' || raw === 'alert') return 'warning'
  if (raw === 'error' || raw === 'critical') return 'danger'
  return 'neutral'
}

export function getStatusIconSpec(tone?: string | null): StatusIconSpec {
  return STATUS_ICONS[normalizeStatusCueTone(tone)]
}

export function renderStatusBadgeSymbol(tone?: string | null): string {
  return getStatusIconSpec(tone).symbol
}

export function getStatusIconSvg(tone?: string | null, size = ICON_SIZE.small): string {
  const spec = getStatusIconSpec(tone)
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="${spec.viewBox}" fill="currentColor" aria-hidden="true"><path d="${spec.svgPath}"/></svg>`
}
