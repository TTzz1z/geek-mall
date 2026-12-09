<script setup lang="ts">
import { computed, ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import type { CartSummary } from '@geek-mall/api-types'
import { isLoggedIn, mobileApi } from '../../api'
import { productCover } from '../../covers'
import { formatCny } from '../../utils/status'

const cart = ref<CartSummary | null>(null)
const loading = ref(true)
const error = ref('')
const actionError = ref('')
const busyId = ref<number | null>(null)

const selectedIds = computed(() =>
  cart.value?.shops.flatMap(s => s.items.filter(i => i.selected && i.saleable && i.stockEnough).map(i => i.id)) ?? []
)

async function load() {
  loading.value = true
  error.value = ''
  actionError.value = ''
  if (!isLoggedIn()) {
    cart.value = null
    loading.value = false
    return
  }
  try {
    cart.value = await mobileApi.request<CartSummary>('/api/v1/trade/cart')
  } catch (e) {
    error.value = e instanceof Error ? e.message : '购物车加载失败'
  } finally {
    loading.value = false
  }
}

async function update(id: number, body: { quantity?: number; selected?: boolean }) {
  if (busyId.value === id) return
  busyId.value = id
  actionError.value = ''
  try {
    cart.value = await mobileApi.request<CartSummary>(`/api/v1/trade/cart/items/${id}`, {
      method: 'PATCH',
      body
    })
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '更新购物车失败'
  } finally {
    busyId.value = null
  }
}

async function remove(id: number) {
  if (busyId.value === id) return
  busyId.value = id
  actionError.value = ''
  try {
    cart.value = await mobileApi.request<CartSummary>(`/api/v1/trade/cart/items/${id}`, { method: 'DELETE' })
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '删除失败'
  } finally {
    busyId.value = null
  }
}

function checkout() {
  if (!selectedIds.value.length) return
  uni.navigateTo({ url: `/pages/checkout/checkout?items=${selectedIds.value.join(',')}` })
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

function goHome() {
  uni.switchTab({ url: '/pages/index/index' })
}

function goProduct(spuId: number) {
  uni.navigateTo({ url: `/pages/product/product?spuId=${spuId}` })
}

onShow(load)
</script>

<template>
  <view class="page cart-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>登录后同步购物车</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <view v-else-if="loading" class="empty">加载购物车中…</view>
    <view v-else-if="error" class="empty state-box">
      <text class="warn">{{ error }}</text>
      <view class="retry-btn" @click="load">重试加载</view>
    </view>
    <view v-else-if="!cart?.shops?.length" class="empty state-box">
      <text>购物车还是空的</text>
      <view class="btn-primary brand cta-inline" @click="goHome">去首页逛逛</view>
    </view>
    <template v-else>
      <view v-if="actionError" class="card warn">{{ actionError }}</view>
      <view v-for="shop in cart.shops" :key="shop.shopId" class="card">
        <text class="shop">{{ shop.shopName }}</text>
        <view v-for="item in shop.items" :key="item.id" class="row">
          <checkbox
            :checked="item.selected"
            :disabled="!item.saleable || !item.stockEnough || busyId === item.id"
            @click="update(item.id, { selected: !item.selected })"
          />
          <image :src="productCover(item.spuId, item.coverUrl)" mode="aspectFill" @click="goProduct(item.spuId)" />
          <view class="meta">
            <text class="item-title" @click="goProduct(item.spuId)">{{ item.titleSnapshot }}</text>
            <text v-if="item.invalidReason" class="warn">{{ item.invalidReason }}</text>
            <text class="price">{{ formatCny(item.currentPrice) }}</text>
            <view class="qty">
              <view
                class="qty-btn"
                :class="{ disabled: item.quantity <= 1 || busyId === item.id }"
                @click="item.quantity > 1 && update(item.id, { quantity: item.quantity - 1 })"
              >−</view>
              <text class="qty-val">{{ item.quantity }}</text>
              <view
                class="qty-btn"
                :class="{ disabled: busyId === item.id }"
                @click="update(item.id, { quantity: item.quantity + 1 })"
              >+</view>
              <text class="del" @click="remove(item.id)">删除</text>
            </view>
          </view>
        </view>
      </view>
      <view class="bar">
        <view>
          <text class="muted">已选 {{ cart.selectedCount }} 件</text>
          <text class="price">{{ formatCny(cart.selectedAmount) }}</text>
        </view>
        <view
          class="btn-primary bar-cta"
          :class="{ disabled: !selectedIds.length }"
          @click="checkout"
        >去结算</view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.cart-page { padding-bottom: calc(140rpx + env(safe-area-inset-bottom)); overflow-x: hidden; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.cta-inline { min-width: 240rpx; padding: 0 36rpx; margin-top: 8rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.shop { font-weight: 700; margin-bottom: 12rpx; display: block; }
.row { display: flex; padding: 20rpx 0; border-top: 1px solid #eef1f3; align-items: flex-start; gap: 14rpx; }
.row checkbox { margin-top: 46rpx; flex-shrink: 0; }
.row image { width: 136rpx; height: 136rpx; border-radius: 16rpx; background: #eef1f3; flex-shrink: 0; }
.meta { flex: 1; min-width: 0; }
.item-title { display: block; font-size: 26rpx; font-weight: 600; line-height: 1.35; word-break: break-word; }
.price { display: block; margin-top: 8rpx; font-weight: 750; color: #ff6a2b; }
.qty { display: flex; margin-top: 14rpx; align-items: center; gap: 12rpx; }
.qty-btn {
  width: 52rpx; height: 52rpx; border-radius: 10rpx; background: #f0f2f4;
  display: flex; align-items: center; justify-content: center; font-weight: 700;
}
.qty-btn.disabled { opacity: 0.45; }
.qty-val { min-width: 44rpx; text-align: center; font-weight: 600; }
.del { margin-left: auto; color: #8b919a; font-size: 24rpx; padding: 8rpx 4rpx; }
.bar {
  position: sticky; bottom: 0; display: flex; justify-content: space-between; align-items: center;
  padding: 16rpx 24rpx calc(16rpx + env(safe-area-inset-bottom)); background: rgba(255,255,255,0.96);
  border-top: 1px solid #eef1f3; box-shadow: 0 -8rpx 24rpx rgba(23,25,28,0.04);
}
.bar-cta { margin: 0; min-width: 200rpx; background: #ff6a2b; border-radius: 999rpx; }
</style>
