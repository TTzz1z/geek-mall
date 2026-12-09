<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { mobileApi } from '../../api'
import { productCover } from '../../covers'
import {
  dedupeHomeShowcase,
  isOwnBrandProduct,
  type DedupeStats,
  type ShowcaseFloor,
  type ShowcaseProduct
} from '../../utils/homeFloors'
import { formatCny } from '../../utils/status'

const query = ref('')
const floors = ref<ShowcaseFloor[]>([])
const hero = ref<ShowcaseProduct | null>(null)
const dedupeStats = ref<DedupeStats | null>(null)
const loading = ref(true)
const error = ref('')
const statusBarH = ref(20)

const FLOOR_BADGES: Record<string, string> = {
  self_operated: '自营整机',
  geek_select: '自有配件',
  flagship: '官方直营',
  third_party: '授权优选',
  phones: '热销手机',
  computers: '桌面办公'
}

function sellerLabel(p: ShowcaseProduct) {
  if (p.sellerLabel) return p.sellerLabel
  if (isOwnBrandProduct(p)) return '自有品牌'
  if (p.shopType === 'SELF_OPERATED') return '平台自营'
  if (p.shopType === 'OFFICIAL_FLAGSHIP') return '官方旗舰店'
  return '第三方店铺'
}

function floorBadge(code: string) {
  return FLOOR_BADGES[code] || '精选'
}

function coverSrc(p: ShowcaseProduct) {
  return productCover(p.id, p.coverUrl)
}

function goSearch() {
  const kw = (query.value || '').trim()
  if (kw) {
    uni.setStorageSync('geek.mobile.categoryKeyword', kw)
  }
  uni.switchTab({ url: '/pages/category/category' })
}

function goProduct(id: number) {
  uni.navigateTo({ url: `/pages/product/product?spuId=${id}` })
}

function goAi() {
  uni.switchTab({ url: '/pages/ai/ai' })
}

function goCategory() {
  uni.switchTab({ url: '/pages/category/category' })
}

async function loadShowcase() {
  loading.value = true
  error.value = ''
  try {
    const data = await mobileApi.request<{ floors: ShowcaseFloor[]; hero?: ShowcaseProduct }>(
      '/api/v1/products/showcase'
    )
    const deduped = dedupeHomeShowcase(data || {})
    floors.value = deduped.floors
    hero.value = deduped.hero
    dedupeStats.value = deduped.stats
  } catch (e) {
    floors.value = []
    hero.value = null
    error.value = e instanceof Error ? e.message : '首页加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  try {
    const sys = uni.getSystemInfoSync()
    statusBarH.value = sys.statusBarHeight || 20
  } catch {
    /* ignore */
  }
  await loadShowcase()
})
</script>

<template>
  <view class="page home">
    <view class="top" :style="{ paddingTop: statusBarH + 'px' }">
      <view class="top-row">
        <text class="brand">GEEK MALL</text>
        <text class="ai-chip" @click="goAi">AI 导购</text>
      </view>
      <view class="search">
        <text class="search-ico">⌕</text>
        <input
          v-model="query"
          class="search-input"
          placeholder="搜索轻薄本、手机、100W 氮化镓"
          confirm-type="search"
          @confirm="goSearch"
        />
        <text class="search-go" @click="goSearch">搜索</text>
      </view>
    </view>

    <view v-if="loading" class="card state-card">
      <text class="muted">正在载入首页精选…</text>
    </view>

    <view v-else-if="error" class="card state-card">
      <text class="warn">{{ error }}</text>
      <view class="retry-btn" @click="loadShowcase">重新加载</view>
    </view>

    <view v-else-if="!hero && !floors.length" class="card state-card">
      <text class="muted">暂无上架精选商品</text>
      <view class="retry-btn" @click="goCategory">去分类逛逛</view>
    </view>

    <template v-else>
      <view v-if="hero" class="hero" @click="goProduct(hero.id)">
        <image class="hero-img" :src="coverSrc(hero)" mode="aspectFill" />
        <view class="hero-veil" />
        <view class="hero-body">
          <text class="tag">今日主推 · {{ sellerLabel(hero) }}</text>
          <text class="title">{{ hero.title }}</text>
          <text class="sub">{{ hero.subtitle || sellerLabel(hero) }}</text>
          <text class="price">{{ formatCny(hero.minPrice) }}</text>
        </view>
      </view>

      <view v-for="floor in floors" :key="floor.code" class="floor" :data-floor-code="floor.code">
        <view class="floor-head">
          <view class="floor-title-row">
            <text class="floor-kicker">{{ floor.code.replace(/_/g, ' ').toUpperCase() }}</text>
            <text class="floor-badge">{{ floorBadge(floor.code) }}</text>
          </view>
          <text class="floor-title">{{ floor.title }}</text>
          <text class="muted floor-sub">{{ floor.subtitle }}</text>
        </view>
        <scroll-view scroll-x class="rail" :show-scrollbar="false">
          <view v-for="item in floor.items" :key="item.id" class="rail-item" @click="goProduct(item.id)">
            <image :src="coverSrc(item)" mode="aspectFill" />
            <text class="item-title">{{ item.title }}</text>
            <text class="item-meta">{{ sellerLabel(item) }}</text>
            <text class="price">{{ formatCny(item.minPrice) }}</text>
          </view>
        </scroll-view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.home {
  background: #f3f5f7;
  overflow-x: hidden;
}
.top {
  padding-left: 24rpx;
  padding-right: 24rpx;
  padding-bottom: 20rpx;
  background: linear-gradient(180deg, #ffffff 0%, #f7f8fa 100%);
}
.top-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 72rpx;
}
.brand {
  font-size: 38rpx;
  font-weight: 800;
  letter-spacing: -1rpx;
  color: #17191c;
}
.ai-chip {
  padding: 10rpx 22rpx;
  border-radius: 999rpx;
  background: #17191c;
  color: #fff;
  font-size: 22rpx;
  font-weight: 650;
}
.search {
  margin-top: 12rpx;
  padding: 10rpx 12rpx 10rpx 22rpx;
  display: flex;
  align-items: center;
  gap: 10rpx;
  background: #fff;
  border-radius: 999rpx;
  border: 1px solid #e8ebef;
  box-sizing: border-box;
}
.search-ico {
  color: #8b919a;
  font-size: 28rpx;
  flex-shrink: 0;
}
.search-input {
  flex: 1;
  min-width: 0;
  min-height: 56rpx;
  font-size: 26rpx;
  color: #17191c;
}
.search-go {
  padding: 10rpx 22rpx;
  border-radius: 999rpx;
  background: #ff6a2b;
  color: #fff;
  font-size: 24rpx;
  font-weight: 650;
  flex-shrink: 0;
}
.state-card {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 18rpx;
  padding: 64rpx 32rpx;
  text-align: center;
}
.retry-btn {
  padding: 14rpx 32rpx;
  border-radius: 999rpx;
  background: #17191c;
  color: #fff;
  font-size: 26rpx;
  font-weight: 600;
}
.hero {
  position: relative;
  margin: 8rpx 24rpx 20rpx;
  height: 400rpx;
  border-radius: 28rpx;
  overflow: hidden;
  background: #1a1f24;
}
.hero-img { width: 100%; height: 100%; }
.hero-veil {
  position: absolute;
  inset: 0;
  background: linear-gradient(0deg, rgba(10, 12, 16, 0.78) 0%, rgba(10, 12, 16, 0.14) 55%, transparent 100%);
}
.hero-body {
  position: absolute;
  left: 28rpx;
  right: 28rpx;
  bottom: 24rpx;
  display: flex;
  flex-direction: column;
}
.tag {
  align-self: flex-start;
  margin-bottom: 10rpx;
  padding: 4rpx 14rpx;
  border-radius: 8rpx;
  background: #ff6a2b;
  color: #fff;
  font-size: 20rpx;
  font-weight: 700;
}
.title {
  color: #fff;
  font-size: 34rpx;
  font-weight: 750;
  line-height: 1.25;
}
.sub {
  margin-top: 8rpx;
  color: rgba(255, 255, 255, 0.78);
  font-size: 24rpx;
}
.price {
  margin-top: 12rpx;
  color: #fff;
  font-size: 34rpx;
  font-weight: 750;
}
.floor {
  margin: 0 0 16rpx;
  padding: 26rpx 0 24rpx 24rpx;
  background: #fff;
}
.floor-head { padding-right: 24rpx; margin-bottom: 18rpx; }
.floor-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12rpx;
}
.floor-kicker {
  color: #ff6a2b;
  font-size: 20rpx;
  font-weight: 750;
  letter-spacing: 0.12em;
}
.floor-badge {
  padding: 4rpx 14rpx;
  border-radius: 999rpx;
  background: #f3f5f7;
  color: #4b5563;
  font-size: 20rpx;
  font-weight: 600;
}
.floor-title {
  display: block;
  margin-top: 6rpx;
  font-size: 34rpx;
  font-weight: 750;
  color: #17191c;
}
.floor-sub {
  display: block;
  margin-top: 4rpx;
}
.rail {
  white-space: nowrap;
  box-sizing: border-box;
}
.rail-item {
  display: inline-flex;
  flex-direction: column;
  width: 260rpx;
  margin-right: 18rpx;
  vertical-align: top;
}
.rail-item image {
  width: 260rpx;
  height: 260rpx;
  border-radius: 18rpx;
  background: #eef1f3;
}
.item-title {
  margin-top: 12rpx;
  font-size: 26rpx;
  font-weight: 650;
  color: #17191c;
  white-space: normal;
  line-height: 1.35;
  min-height: 70rpx;
  max-height: 72rpx;
  overflow: hidden;
}
.item-meta {
  margin-top: 6rpx;
  color: #6b7280;
  font-size: 22rpx;
}
.rail-item .price {
  margin-top: 8rpx;
  color: #ff6a2b;
  font-size: 30rpx;
}
</style>
