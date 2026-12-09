import { nextTick } from 'vue'
import { formatCny } from '@geek-mall/shared-utils'

export function formatPrice(value: unknown, fallback = '—'): string {
  return formatCny(value, { minimumFractionDigits: 0, maximumFractionDigits: 2, fallback })
}

export const PROMOTION_DISCLOSURES = {
  seckill: '限时秒杀价仅限活动库存内单品下单，不与平台满减优惠券叠加；提交后以实时库存锁定为准。',
  productPricing: (skuLabel?: string) =>
    `销售价为当前规格（${skuLabel || '默认规格'}）单品售价；会员折扣、满减优惠券与积分抵扣将在确认订单页按适用门槛与实时库存试算。`,
  checkoutPromo:
    '优惠券与积分抵扣按商品金额及适用门槛实时试算；切换地址、优惠券或积分将刷新结算快照并作废旧令牌，下单失败可修正后重试。'
} as const

export type FocusTarget = HTMLElement | { $el?: unknown } | null | undefined

function toElement(target: FocusTarget): HTMLElement | null {
  if (!target) return null
  if (typeof HTMLElement !== 'undefined' && target instanceof HTMLElement) {
    return target
  }
  if (typeof target === 'object' && '$el' in target && target.$el instanceof HTMLElement) {
    return target.$el
  }
  if (typeof target === 'object' && 'focus' in target && typeof (target as { focus?: unknown }).focus === 'function') {
    return target as HTMLElement
  }
  return null
}

export async function focusActionable(
  ...getters: Array<() => FocusTarget>
): Promise<boolean> {
  await nextTick()
  for (const getTarget of getters) {
    const el = toElement(getTarget())
    if (el && typeof el.focus === 'function') {
      el.focus()
      return true
    }
  }
  return false
}
