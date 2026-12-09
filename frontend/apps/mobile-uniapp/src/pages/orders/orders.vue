<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad, onShow } from '@dcloudio/uni-app'
import type { TradeOrderDetail, TradeOrderSummary } from '@geek-mall/api-types'
import { isLoggedIn, mobileApi } from '../../api'
import { formatCny, formatOrderStatus } from '../../utils/status'

const orders = ref<TradeOrderSummary[]>([])
const loading = ref(true)
const error = ref('')
const actionError = ref('')
const activeTab = ref<'ALL' | 'PENDING_PAYMENT' | 'PAID' | 'COMPLETED' | 'CANCELLED'>('ALL')
const expandedOrderNo = ref('')
const detailMap = ref<Record<string, TradeOrderDetail>>({})
const detailLoadingNo = ref('')
const cancellingNo = ref('')

const tabs: Array<{ key: typeof activeTab.value; label: string }> = [
  { key: 'ALL', label: '全部' },
  { key: 'PENDING_PAYMENT', label: '待支付' },
  { key: 'PAID', label: '已支付' },
  { key: 'COMPLETED', label: '已完成' },
  { key: 'CANCELLED', label: '已取消' }
]

const filteredOrders = computed(() => {
  if (activeTab.value === 'ALL') return orders.value
  if (activeTab.value === 'PENDING_PAYMENT') {
    return orders.value.filter(o => o.status === 'CREATED' || o.status === 'PENDING_PAYMENT')
  }
  if (activeTab.value === 'PAID') {
    return orders.value.filter(o => ['PAID', 'PARTIAL_SHIPPED', 'SHIPPED'].includes(o.status))
  }
  return orders.value.filter(o => o.status === activeTab.value)
})

async function load() {
  loading.value = true
  error.value = ''
  actionError.value = ''
  if (!isLoggedIn()) {
    orders.value = []
    loading.value = false
    return
  }
  try {
    const data = await mobileApi.request<{ items?: TradeOrderSummary[] } | TradeOrderSummary[]>('/api/v1/trade/orders')
    orders.value = Array.isArray(data) ? data : (data.items ?? [])
    if (expandedOrderNo.value) {
      await loadDetail(expandedOrderNo.value)
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '订单列表加载失败'
  } finally {
    loading.value = false
  }
}

async function loadDetail(orderNo: string) {
  detailLoadingNo.value = orderNo
  actionError.value = ''
  try {
    const detail = await mobileApi.request<TradeOrderDetail>(`/api/v1/trade/orders/${encodeURIComponent(orderNo)}`)
    detailMap.value = { ...detailMap.value, [orderNo]: detail }
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '订单详情加载失败'
  } finally {
    detailLoadingNo.value = ''
  }
}

async function toggleDetail(orderNo: string) {
  if (expandedOrderNo.value === orderNo) {
    expandedOrderNo.value = ''
    return
  }
  expandedOrderNo.value = orderNo
  if (!detailMap.value[orderNo]) {
    await loadDetail(orderNo)
  }
}

async function cancelOrder(orderNo: string) {
  if (cancellingNo.value) return
  cancellingNo.value = orderNo
  actionError.value = ''
  try {
    await mobileApi.request(`/api/v1/trade/orders/${encodeURIComponent(orderNo)}/cancel`, { method: 'POST' })
    uni.showToast({ title: '订单已取消', icon: 'success' })
    await load()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '取消订单失败'
  } finally {
    cancellingNo.value = ''
  }
}

function pay(orderNo: string) {
  uni.navigateTo({ url: `/pages/payment/payment?orderNo=${encodeURIComponent(orderNo)}` })
}

function goAftersaleApply(orderNo: string, sub: Record<string, any>, item: Record<string, any>) {
  const maxQty = Number(item.remainingRefundableQty ?? item.quantity ?? 1)
  const maxAmount = Number(item.remainingRefundableAmount ?? item.payableAmount ?? 0)
  const params = [
    `apply=1`,
    `orderNo=${encodeURIComponent(orderNo)}`,
    `orderItemId=${encodeURIComponent(String(item.id || ''))}`,
    `merchantId=${encodeURIComponent(String(sub.merchantId || ''))}`,
    `maxQty=${encodeURIComponent(String(maxQty))}`,
    `maxAmount=${encodeURIComponent(String(maxAmount))}`,
    `title=${encodeURIComponent(String(item.title || `SKU ${item.skuId}`))}`
  ]
  uni.navigateTo({ url: `/pages/aftersales/aftersales?${params.join('&')}` })
}

function goHome() {
  uni.switchTab({ url: '/pages/index/index' })
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

onLoad((q) => {
  if (q?.orderNo) {
    expandedOrderNo.value = String(q.orderNo)
  }
})

onShow(load)
</script>

<template>
  <view class="page orders-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>登录后查看订单与售后入口</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <template v-else>
      <scroll-view scroll-x class="tabs" :show-scrollbar="false">
        <view
          v-for="tab in tabs"
          :key="tab.key"
          class="tab-chip"
          :class="{ active: activeTab === tab.key }"
          @click="activeTab = tab.key"
        >{{ tab.label }}</view>
      </scroll-view>

      <view v-if="actionError" class="card warn">{{ actionError }}</view>
      <view v-if="loading" class="empty">加载订单中…</view>
      <view v-else-if="error" class="empty state-box">
        <text class="warn">{{ error }}</text>
        <view class="retry-btn" @click="load">重试加载</view>
      </view>
      <view v-else-if="!filteredOrders.length" class="empty state-box">
        <text>当前筛选下暂无订单</text>
        <view class="btn-primary brand cta-inline" @click="goHome">去首页逛逛</view>
      </view>
      <view v-else v-for="o in filteredOrders" :key="o.orderNo" class="card order-card">
        <view class="order-head" @click="toggleDetail(o.orderNo)">
          <view class="order-no-wrap">
            <text class="no">{{ o.orderNo }}</text>
            <text class="muted">{{ o.createdAt }}</text>
          </view>
          <text class="status-pill">{{ formatOrderStatus(o.status) }}</text>
        </view>
        <view class="order-amount-row">
          <text class="price">{{ formatCny(o.payableAmount) }}</text>
          <text class="link" @click="toggleDetail(o.orderNo)">
            {{ expandedOrderNo === o.orderNo ? '收起明细 ▲' : '查看明细 / 售后 ▼' }}
          </text>
        </view>

        <view v-if="o.status === 'CREATED' || o.status === 'PENDING_PAYMENT'" class="btn-row">
          <view class="btn-outline" @click="cancelOrder(o.orderNo)">
            {{ cancellingNo === o.orderNo ? '取消中…' : '取消订单' }}
          </view>
          <view class="btn-primary brand btn-flex" @click="pay(o.orderNo)">去支付</view>
        </view>

        <view v-if="expandedOrderNo === o.orderNo" class="detail-box">
          <text v-if="detailLoadingNo === o.orderNo" class="muted">正在加载订单明细…</text>
          <template v-else-if="detailMap[o.orderNo]">
            <text v-if="detailMap[o.orderNo].address" class="muted addr-line">
              收货：{{ detailMap[o.orderNo].address.receiver }} · {{ detailMap[o.orderNo].address.mobile }} · {{ detailMap[o.orderNo].address.detail }}
            </text>
            <view v-for="sub in detailMap[o.orderNo].subOrders" :key="sub.subOrderNo" class="sub-box">
              <text class="sub-shop">{{ sub.shopName }} · {{ formatOrderStatus(sub.status) }}</text>
              <view v-for="item in sub.items" :key="item.id" class="sub-item">
                <view class="sub-item-info">
                  <text class="sub-item-title">{{ item.title }}</text>
                  <text class="muted">数量 × {{ item.quantity }} · 实付 {{ formatCny(item.payableAmount) }}</text>
                </view>
                <view
                  v-if="['PAID', 'PARTIAL_SHIPPED', 'SHIPPED', 'COMPLETED'].includes(o.status)"
                  class="aftersale-btn"
                  @click="goAftersaleApply(o.orderNo, sub, item)"
                >申请售后</view>
              </view>
            </view>
          </template>
        </view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.orders-page { overflow-x: hidden; }
.tabs { white-space: nowrap; padding: 16rpx 24rpx 4rpx; background: #fff; border-bottom: 1px solid #eef1f3; }
.tab-chip {
  display: inline-block; margin-right: 12rpx; padding: 10rpx 24rpx; border-radius: 999rpx;
  background: #f3f5f7; color: #4b5563; font-size: 24rpx; font-weight: 600;
}
.tab-chip.active { background: #17191c; color: #fff; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.cta-inline { min-width: 220rpx; padding: 0 36rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.order-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12rpx; }
.order-no-wrap { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 4rpx; }
.no { font-weight: 700; word-break: break-all; }
.status-pill {
  padding: 6rpx 16rpx; border-radius: 999rpx; background: #f3f5f7; color: #17191c; font-size: 22rpx; font-weight: 600; flex-shrink: 0;
}
.order-amount-row { display: flex; justify-content: space-between; align-items: center; margin-top: 14rpx; }
.price { font-size: 32rpx; font-weight: 800; color: #17191c; }
.link { font-size: 24rpx; color: #ff6a2b; font-weight: 600; }
.btn-row { display: flex; gap: 16rpx; margin-top: 18rpx; }
.btn-outline {
  flex: 1; min-height: 76rpx; border-radius: 999rpx; border: 2rpx solid #d0d5dd;
  display: flex; align-items: center; justify-content: center; font-size: 26rpx; font-weight: 600;
}
.btn-flex { flex: 1; margin-top: 0 !important; min-height: 76rpx; }
.detail-box { margin-top: 18rpx; padding-top: 16rpx; border-top: 1rpx solid #eef1f3; }
.addr-line { display: block; margin-bottom: 12rpx; line-height: 1.45; }
.sub-box { margin-top: 12rpx; padding: 16rpx; border-radius: 14rpx; background: #f8fafc; }
.sub-shop { display: block; font-size: 24rpx; font-weight: 700; margin-bottom: 10rpx; }
.sub-item { display: flex; align-items: center; justify-content: space-between; gap: 12rpx; padding: 10rpx 0; border-top: 1rpx solid #e8ebef; }
.sub-item-info { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 4rpx; }
.sub-item-title { font-size: 26rpx; font-weight: 600; word-break: break-word; }
.aftersale-btn {
  padding: 10rpx 20rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 22rpx; font-weight: 600; flex-shrink: 0;
}
</style>
