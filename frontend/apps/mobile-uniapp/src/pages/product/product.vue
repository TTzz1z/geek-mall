<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { isLoggedIn, mobileApi } from '../../api'
import { productCover } from '../../covers'
import { formatCny } from '../../utils/status'

type SkuAttr = { name: string; value: string }
type Sku = {
  id: number
  skuCode?: string
  salePrice: number
  marketPrice?: number
  status?: string
  saleAttributes?: SkuAttr[]
}
type Product = {
  id: number
  title: string
  subtitle: string
  brandName: string
  categoryName: string
  minPrice: number
  coverUrl: string
  shopId: number
  shopName: string
  skus: Sku[]
}

const spuId = ref('')
const product = ref<Product | null>(null)
const selectedSkuId = ref<number | null>(null)
const quantity = ref(1)
const error = ref('')
const actionError = ref('')
const actionSuccess = ref('')
const loading = ref(true)
const adding = ref(false)

const sku = computed(() => product.value?.skus?.find(s => s.id === selectedSkuId.value) ?? product.value?.skus?.[0])
const skuLabel = computed(() => {
  if (!sku.value) return ''
  return sku.value.saleAttributes?.map(a => a.value).join(' / ') || sku.value.skuCode || `SKU ${sku.value.id}`
})
const skuAvailable = computed(() => {
  if (!sku.value?.id) return false
  return !sku.value.status || sku.value.status === 'ON_SALE' || sku.value.status === 'ENABLED'
})

async function load() {
  if (!spuId.value) {
    loading.value = false
    error.value = '缺少商品编号'
    return
  }
  loading.value = true
  error.value = ''
  actionError.value = ''
  try {
    product.value = await mobileApi.request<Product>(`/api/v1/products/spus/${spuId.value}`)
    const firstValid = product.value?.skus?.find(s => !s.status || s.status === 'ON_SALE' || s.status === 'ENABLED')
    selectedSkuId.value = firstValid?.id ?? product.value?.skus?.[0]?.id ?? null
    quantity.value = 1
  } catch (e) {
    product.value = null
    error.value = e instanceof Error ? e.message : '商品加载失败'
  } finally {
    loading.value = false
  }
}

function selectSku(item: Sku) {
  selectedSkuId.value = item.id
  actionError.value = ''
  actionSuccess.value = ''
}

async function addCart() {
  if (!sku.value?.id || !skuAvailable.value || adding.value) return
  if (!isLoggedIn()) {
    uni.switchTab({ url: '/pages/user/user' })
    return
  }
  adding.value = true
  actionError.value = ''
  actionSuccess.value = ''
  try {
    await mobileApi.request('/api/v1/trade/cart/items', {
      method: 'POST',
      body: { skuId: sku.value.id, quantity: quantity.value }
    })
    actionSuccess.value = `已将「${skuLabel.value || product.value?.title}」加入购物车`
    uni.showToast({ title: '已加入购物车', icon: 'success' })
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '加购失败，请重试'
  } finally {
    adding.value = false
  }
}

function buyNow() {
  if (!sku.value?.id || !skuAvailable.value) return
  if (!isLoggedIn()) {
    uni.switchTab({ url: '/pages/user/user' })
    return
  }
  uni.navigateTo({
    url: `/pages/checkout/checkout?mode=buyNow&skuId=${encodeURIComponent(String(sku.value.id))}&quantity=${encodeURIComponent(String(quantity.value))}`
  })
}

async function favorite() {
  if (!isLoggedIn()) {
    uni.switchTab({ url: '/pages/user/user' })
    return
  }
  try {
    await mobileApi.request(`/api/v1/user/favorites/${spuId.value}`, { method: 'POST' })
    uni.showToast({ title: '已收藏', icon: 'success' })
  } catch (e) {
    uni.showToast({ title: e instanceof Error ? e.message : '收藏失败', icon: 'none' })
  }
}

function goCart() {
  uni.switchTab({ url: '/pages/cart/cart' })
}

function goHome() {
  uni.switchTab({ url: '/pages/index/index' })
}

onLoad((q) => {
  spuId.value = String(q?.spuId || '')
  void load()
})
</script>

<template>
  <view class="page product-page">
    <view v-if="loading" class="empty">加载商品信息中…</view>
    <view v-else-if="error" class="empty state-box">
      <text class="warn">{{ error }}</text>
      <view class="retry-btn" @click="load">重试加载</view>
    </view>
    <view v-else-if="!product" class="empty state-box">
      <text class="muted">商品不存在或已下架</text>
      <view class="retry-btn" @click="goHome">返回首页</view>
    </view>
    <template v-else>
      <image class="cover" :src="productCover(product.id, product.coverUrl)" mode="aspectFill" />
      <view class="card">
        <text class="muted">{{ product.brandName }} / {{ product.categoryName }}</text>
        <text class="title">{{ product.title }}</text>
        <text class="muted subtitle">{{ product.subtitle }}</text>
        <view class="price-row">
          <text class="price-label">销售价</text>
          <text class="price">{{ formatCny(sku?.salePrice ?? product.minPrice) }}</text>
          <text v-if="sku?.marketPrice && Number(sku.marketPrice) > Number(sku.salePrice)" class="market-price">
            {{ formatCny(sku.marketPrice) }}
          </text>
        </view>
        <text class="muted promo-note">
          当前规格（{{ skuLabel || '默认规格' }}）商品售价；会员折扣、优惠券与积分抵扣将在结算页试算。
        </text>

        <view v-if="product.skus?.length" class="sku-section">
          <text class="sku-heading">选择规格</text>
          <view class="sku-list">
            <view
              v-for="item in product.skus"
              :key="item.id"
              class="sku-chip"
              :class="{
                active: (sku?.id ?? null) === item.id,
                unavailable: item.status && item.status !== 'ON_SALE' && item.status !== 'ENABLED'
              }"
              @click="selectSku(item)"
            >
              <text class="sku-name">{{ item.saleAttributes?.map(a => a.value).join(' / ') || item.skuCode || `SKU ${item.id}` }}</text>
              <text class="muted">{{ formatCny(item.salePrice) }}</text>
            </view>
          </view>
        </view>

        <view class="qty-row">
          <text class="sku-heading">购买数量</text>
          <view class="qty-controls">
            <view class="qty-btn" @click="quantity = Math.max(1, quantity - 1)">-</view>
            <text class="qty-val">{{ quantity }}</text>
            <view class="qty-btn" @click="quantity = Math.min(99, quantity + 1)">+</view>
          </view>
        </view>

        <view class="shop-row">
          <text class="muted">店铺：{{ product.shopName }}</text>
          <text class="shop-tag">{{ skuAvailable ? '现货在售' : '规格暂不可售' }}</text>
        </view>

        <text v-if="actionError" class="warn feedback">{{ actionError }}</text>
        <view v-if="actionSuccess" class="ok feedback-row">
          <text class="ok">{{ actionSuccess }}</text>
          <text class="cart-link" @click="goCart">查看购物车 ›</text>
        </view>
      </view>

      <view class="sticky-cta-bar">
        <view class="bar-icon-btn" @click="favorite">
          <text class="bar-icon">♡</text>
          <text class="bar-icon-txt">收藏</text>
        </view>
        <view class="bar-icon-btn" @click="goCart">
          <text class="bar-icon">🛒</text>
          <text class="bar-icon-txt">购物车</text>
        </view>
        <button
          class="bar-btn secondary" :disabled="adding || !skuAvailable"
          :class="{ disabled: adding || !skuAvailable }"
          @click="addCart"
        >
          {{ adding ? '加入中…' : (isLoggedIn() ? '加入购物车' : '登录后加购') }}
        </button>
        <button
          class="bar-btn primary" :disabled="!skuAvailable"
          :class="{ disabled: !skuAvailable }"
          @click="buyNow"
        >
          {{ isLoggedIn() ? '立即购买' : '登录后购买' }}
        </button>
      </view>
    </template>
  </view>
</template>

<style scoped>
.product-page {
  padding-bottom: calc(164rpx + env(safe-area-inset-bottom));
  overflow-x: hidden;
}
.cover { width: 100%; height: 680rpx; background: #e8ebef; }
.title { display: block; margin-top: 10rpx; font-size: 38rpx; font-weight: 800; line-height: 1.3; word-break: break-word; }
.subtitle { display: block; margin-top: 8rpx; line-height: 1.5; }
.price-row { display: flex; align-items: baseline; flex-wrap: wrap; gap: 12rpx; margin-top: 18rpx; }
.price-label { font-size: 24rpx; color: #64748b; }
.price { font-size: 40rpx; font-weight: 800; color: #ff6a2b; }
.market-price { font-size: 26rpx; color: #94a3b8; text-decoration: line-through; }
.promo-note { display: block; margin-top: 8rpx; font-size: 24rpx; line-height: 1.5; }
.sku-section { margin-top: 24rpx; }
.sku-heading { font-size: 26rpx; font-weight: 700; color: #17191c; }
.sku-list { display: flex; flex-wrap: wrap; gap: 12rpx; margin-top: 12rpx; }
.sku-chip {
  padding: 12rpx 18rpx;
  border-radius: 12rpx;
  border: 2rpx solid #e2e8f0;
  background: #f8fafc;
  display: flex;
  flex-direction: column;
  gap: 4rpx;
  font-size: 24rpx;
  max-width: 100%;
  box-sizing: border-box;
}
.sku-chip.active { border-color: #ff6a2b; background: #fff7ed; }
.sku-chip.unavailable { opacity: 0.5; }
.sku-name { font-weight: 600; word-break: break-word; }
.qty-row { display: flex; align-items: center; justify-content: space-between; margin-top: 24rpx; }
.qty-controls { display: flex; align-items: center; gap: 16rpx; }
.qty-btn {
  width: 60rpx; height: 60rpx; border-radius: 12rpx; background: #f0f2f4;
  display: flex; justify-content: center; align-items: center; font-weight: 700; font-size: 30rpx;
}
.qty-val { min-width: 44rpx; text-align: center; font-weight: 700; }
.shop-row {
  display: flex; align-items: center; justify-content: space-between; gap: 12rpx;
  margin-top: 20rpx; padding-top: 16rpx; border-top: 1rpx solid #eef1f3;
}
.shop-tag { font-size: 22rpx; color: #1b7a4a; background: #eef9f2; padding: 4rpx 14rpx; border-radius: 999rpx; }
.feedback { display: block; margin-top: 16rpx; }
.feedback-row {
  display: flex; align-items: center; justify-content: space-between; gap: 12rpx;
  margin-top: 16rpx; padding: 14rpx 18rpx; border-radius: 12rpx; background: #eef9f2;
}
.cart-link { font-size: 24rpx; color: #ff6a2b; font-weight: 700; flex-shrink: 0; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.sticky-cta-bar {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 12rpx;
  padding: 16rpx 20rpx calc(16rpx + env(safe-area-inset-bottom));
  background: rgba(255, 255, 255, 0.98);
  border-top: 1px solid #eef1f3;
  box-shadow: 0 -8rpx 24rpx rgba(23, 25, 28, 0.06);
  box-sizing: border-box;
}
.bar-icon-btn {
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  min-width: 72rpx; flex-shrink: 0;
}
.bar-icon { font-size: 30rpx; line-height: 1.1; }
.bar-icon-txt { font-size: 20rpx; color: #64748b; margin-top: 4rpx; }
.bar-btn {
  flex: 1;
  min-width: 0;
  min-height: 82rpx;
  padding: 0 12rpx;
  border-radius: 999rpx;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 26rpx;
  font-weight: 700;
  text-align: center;
}
.bar-btn.secondary { border: 2rpx solid #17191c; color: #17191c; background: #fff; }
.bar-btn.primary { background: #ff6a2b; color: #fff; }
.bar-btn.disabled { opacity: 0.45; }
</style>
