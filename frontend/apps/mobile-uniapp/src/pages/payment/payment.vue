<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad, onShow } from '@dcloudio/uni-app'
import type { TradeOrderDetail } from '@geek-mall/api-types'
import { isLoggedIn, mobileApi } from '../../api'
import { formatCny, formatOrderStatus } from '../../utils/status'

const orderNo = ref('')
const order = ref<TradeOrderDetail | null>(null)
const fetching = ref(true)
const fetchError = ref('')
const loading = ref(false)
const paid = ref(false)
const message = ref('')
const error = ref('')
const paymentNo = ref('')

const isAlreadyPaid = computed(() =>
  paid.value ||
  (order.value != null && ['PAID', 'PARTIAL_SHIPPED', 'SHIPPED', 'COMPLETED'].includes(order.value.status))
)
const isClosed = computed(() => order.value?.status === 'CANCELLED')

async function loadOrder() {
  if (!orderNo.value) {
    fetching.value = false
    fetchError.value = '缺少订单号，请从订单列表重新进入'
    return
  }
  if (!isLoggedIn()) {
    fetching.value = false
    return
  }
  fetching.value = true
  fetchError.value = ''
  try {
    const detail = await mobileApi.request<TradeOrderDetail>(
      `/api/v1/trade/orders/${encodeURIComponent(orderNo.value)}`
    )
    order.value = detail
    if (['PAID', 'PARTIAL_SHIPPED', 'SHIPPED', 'COMPLETED'].includes(detail.status)) {
      paid.value = true
      if (!message.value) {
        message.value = '订单已完成支付，可查看订单详情或物流进展'
      }
    }
  } catch (e) {
    fetchError.value = e instanceof Error ? e.message : '订单状态查询失败'
  } finally {
    fetching.value = false
  }
}

async function paySimulated() {
  if (!orderNo.value || loading.value || isAlreadyPaid.value || isClosed.value) return
  loading.value = true
  error.value = ''
  try {
    const payment = await mobileApi.request<{ paymentNo: string }>('/api/v1/payments', {
      method: 'POST',
      body: { orderNo: orderNo.value, channel: 'SIMULATED' }
    })
    paymentNo.value = payment.paymentNo
    await mobileApi.request(`/api/v1/payments/${payment.paymentNo}/simulate`, { method: 'POST' })
    paid.value = true
    message.value = '支付成功（展示通道，无真实扣款）'
    await loadOrder()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '支付失败，请重试'
  } finally {
    loading.value = false
  }
}

function goOrders() {
  uni.navigateTo({ url: `/pages/orders/orders?orderNo=${encodeURIComponent(orderNo.value)}` })
}

function goHome() {
  uni.switchTab({ url: '/pages/index/index' })
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

onLoad((q) => {
  orderNo.value = String(q?.orderNo || '')
  void loadOrder()
})

onShow(() => {
  if (orderNo.value && isLoggedIn()) {
    void loadOrder()
  }
})
</script>

<template>
  <view class="page payment-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>请先登录后完成支付</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <view v-else-if="fetching && !order" class="empty">正在确认订单支付状态…</view>
    <view v-else-if="fetchError && !order" class="empty state-box">
      <text class="warn">{{ fetchError }}</text>
      <view class="actions-row">
        <view class="retry-btn" @click="loadOrder">重试查询</view>
        <view class="ghost-btn" @click="goOrders">我的订单</view>
      </view>
    </view>
    <view v-else class="card">
      <text class="h">收银台</text>
      <text class="muted meta-line">订单号：{{ orderNo || '—' }}</text>
      <text v-if="order" class="muted meta-line">订单状态：{{ formatOrderStatus(order.status) }}</text>
      <text v-if="order" class="payable">{{ formatCny(order.payableAmount) }}</text>
      <text class="muted meta-line">本展示项目使用模拟支付，不会产生真实扣款</text>
      <text v-if="paymentNo" class="muted meta-line">支付单号：{{ paymentNo }}</text>

      <text v-if="message" class="ok status-banner">{{ message }}</text>
      <text v-if="error" class="warn status-banner">{{ error }}</text>

      <view v-if="isClosed" class="actions-col">
        <text class="warn">该订单已取消，无法继续支付</text>
        <view class="btn-primary" @click="goOrders">查看我的订单</view>
      </view>
      <view v-else-if="!isAlreadyPaid" class="actions-col">
        <view class="btn-primary brand" :class="{ disabled: loading || !orderNo }" @click="paySimulated">
          {{ loading ? '支付处理中…' : '确认模拟支付' }}
        </view>
        <view class="btn-ghost" @click="loadOrder">刷新支付结果</view>
      </view>
      <view v-else class="actions-col">
        <view class="btn-primary brand" @click="goOrders">查看订单详情</view>
        <view class="btn-ghost" @click="goHome">返回首页继续逛</view>
      </view>
    </view>
  </view>
</template>

<style scoped>
.payment-page { overflow-x: hidden; }
.h { font-size: 36rpx; font-weight: 800; display: block; }
.meta-line { display: block; margin-top: 10rpx; word-break: break-all; }
.payable { display: block; margin-top: 18rpx; font-size: 44rpx; font-weight: 800; color: #ff6a2b; }
.status-banner { display: block; margin-top: 16rpx; line-height: 1.5; }
.actions-col { display: flex; flex-direction: column; gap: 12rpx; margin-top: 20rpx; }
.actions-row { display: flex; gap: 16rpx; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.cta-inline { min-width: 220rpx; padding: 0 36rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.ghost-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #e8ebef; color: #17191c; font-size: 26rpx; font-weight: 600;
}
.btn-ghost {
  display: flex; justify-content: center; align-items: center;
  min-height: 82rpx; border-radius: 999rpx; background: #f0f2f4; font-weight: 650;
}
</style>
