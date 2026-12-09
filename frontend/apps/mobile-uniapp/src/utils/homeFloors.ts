export type ShowcaseProduct = {
  id: number
  title: string
  subtitle?: string
  minPrice: number
  coverUrl: string
  brandName?: string
  shopName?: string
  sellerLabel?: string
  shopType?: string
  ownBrand?: boolean
}

export type ShowcaseFloor = {
  code: string
  title: string
  subtitle: string
  items: ShowcaseProduct[]
}

export type DedupeStats = {
  beforeTotalCards: number
  beforeUniqueCount: number
  beforeOverlapCount: number
  afterTotalCards: number
  afterUniqueCount: number
  afterOverlapCount: number
}

export function isOwnBrandProduct(product: ShowcaseProduct): boolean {
  if (product.ownBrand) return true
  const brand = (product.brandName || '').trim().toUpperCase()
  if (brand === 'GEEK SELECT') return true
  return (product.title || '').toUpperCase().includes('GEEK SELECT')
}

const FLOOR_INTENT_OVERRIDES: Record<string, { title?: string; subtitle?: string }> = {
  self_operated: {
    title: 'GEEK 自营精选',
    subtitle: '平台自营采购的旗舰主机、手机与智能穿戴'
  },
  geek_select: {
    title: 'GEEK SELECT 自有品牌',
    subtitle: '自有品牌快充、键鼠、扩展坞与通勤声学配件'
  },
  flagship: {
    title: '品牌旗舰店',
    subtitle: '官方直营旗舰新品与整机'
  },
  third_party: {
    title: '第三方优选',
    subtitle: '授权专营显示器与外设好物'
  }
}

/**
 * Deduplicate showcase Hero + floors so the first two screens show zero overlapping SPUs
 * and separate self-operated flagship digital products from GEEK SELECT own-brand accessories.
 */
export function dedupeHomeShowcase(data: {
  floors?: ShowcaseFloor[]
  hero?: ShowcaseProduct | null
}): {
  hero: ShowcaseProduct | null
  floors: ShowcaseFloor[]
  stats: DedupeStats
} {
  const rawFloors = (data.floors || []).map(floor => ({
    ...floor,
    items: [...(floor.items || [])]
  }))

  const beforeIds: number[] = []
  if (data.hero?.id) beforeIds.push(data.hero.id)
  for (const floor of rawFloors) {
    for (const item of floor.items) {
      beforeIds.push(item.id)
    }
  }
  const beforeUnique = new Set(beforeIds)

  const selfOpFloor = rawFloors.find(f => f.code === 'self_operated')
  const nonOwnSelfOp = selfOpFloor?.items.filter(item => !isOwnBrandProduct(item)) || []

  let hero: ShowcaseProduct | null = data.hero && data.hero.id ? data.hero : null
  if (hero && isOwnBrandProduct(hero) && nonOwnSelfOp.length > 0) {
    // Keep GEEK SELECT accessories grouped in the geek_select floor and showcase a self-operated flagship in Hero.
    hero = nonOwnSelfOp[0]
  } else if (!hero) {
    hero = nonOwnSelfOp[0] || rawFloors[0]?.items?.[0] || null
  }

  const seenIds = new Set<number>()
  if (hero?.id) seenIds.add(hero.id)

  const floors: ShowcaseFloor[] = []
  for (const rawFloor of rawFloors) {
    let candidates = rawFloor.items
    if (rawFloor.code === 'self_operated') {
      const nonOwn = candidates.filter(item => !isOwnBrandProduct(item))
      candidates = nonOwn.length > 0 ? nonOwn : candidates
    } else if (rawFloor.code === 'geek_select') {
      const ownOnly = candidates.filter(item => isOwnBrandProduct(item))
      candidates = ownOnly.length > 0 ? ownOnly : candidates
    }

    const dedupedItems: ShowcaseProduct[] = []
    for (const item of candidates) {
      if (!item?.id || seenIds.has(item.id)) continue
      seenIds.add(item.id)
      dedupedItems.push(item)
    }

    if (!dedupedItems.length) continue
    const override = FLOOR_INTENT_OVERRIDES[rawFloor.code]
    floors.push({
      ...rawFloor,
      title: override?.title || rawFloor.title,
      subtitle: override?.subtitle || rawFloor.subtitle,
      items: dedupedItems
    })
  }

  const afterIds: number[] = []
  if (hero?.id) afterIds.push(hero.id)
  for (const floor of floors) {
    for (const item of floor.items) {
      afterIds.push(item.id)
    }
  }
  const afterUnique = new Set(afterIds)

  return {
    hero,
    floors,
    stats: {
      beforeTotalCards: beforeIds.length,
      beforeUniqueCount: beforeUnique.size,
      beforeOverlapCount: Math.max(0, beforeIds.length - beforeUnique.size),
      afterTotalCards: afterIds.length,
      afterUniqueCount: afterUnique.size,
      afterOverlapCount: Math.max(0, afterIds.length - afterUnique.size)
    }
  }
}
