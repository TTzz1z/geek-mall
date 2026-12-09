<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { PhClipboard as Clipboard } from '@phosphor-icons/vue'
import type { TradeOrderSummary } from '@geek-mall/api-types'
import { getOrderStatusMeta } from '@geek-mall/business-enums'
import { renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { formatDateTime } from '@geek-mall/shared-utils'
import { tradeApi } from '../api/trade'
import { formatPrice } from '../utils/trade-helpers'

const route = useRoute()
const orders = ref<TradeOrderSummary[]>([])
const loading = ref(true)
const error = ref('')
const filter = ref(String(route.query.status || ''))

async function load() {
  loading.value = true
  error.value = ''
  try {
    orders.value = await tradeApi.orders(filter.value)
  } catch (e) {
    error.value = e instanceof Error ? e.message : '订单加载失败'
  } finally {
    loading.value = false
  }
}

watch(() => route.query.status, v => {
  filter.value = String(v || '')
  void load()
})

onMounted(load)
</script>

<template>
  <div class="account-panel">
    <header class="panel-head">
      <h1>我的订单</h1>
      <div class="status-tabs soft" role="group" aria-label="订单状态筛选">
        <button
          v-for="item in [{ v: '', l: '全部' }, { v: 'PENDING_PAYMENT', l: '待支付' }, { v: 'PAID', l: '已支付' }, { v: 'CANCELLED', l: '已关闭' }]"
          :key="item.v"
          type="button"
          :aria-pressed="filter === item.v"
          :class="{ active: filter === item.v }"
          @click="filter = item.v; load()"
        >{{ item.l }}</button>
      </div>
    </header>

    <div v-if="loading" class="account-empty" aria-live="polite">正在载入订单…</div>
    <div v-else-if="error" class="account-empty" role="alert">
      <p class="inline-error">{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/search">继续购物</RouterLink>
      </div>
    </div>
    <div v-else-if="!orders.length" class="account-empty soft">
      <Clipboard :size="48" weight="thin" aria-hidden="true" />
      <h3>暂无订单</h3>
      <p>下单后可在此查看进度与物流</p>
      <RouterLink class="account-cta" to="/search">去选购</RouterLink>
    </div>
    <div v-else class="recent-orders" aria-live="polite">
      <RouterLink
        v-for="order in orders"
        :key="order.orderNo"
        :to="`/user/orders/${order.orderNo}`"
        class="recent-order"
      >
        <div>
          <strong>{{ order.orderNo }}</strong>
          <span>{{ formatDateTime(order.createdAt) }}</span>
        </div>
        <em>
          <span aria-hidden="true">{{ renderStatusBadgeSymbol(getOrderStatusMeta(order.status).tone) }}</span>
          {{ getOrderStatusMeta(order.status).label }}
        </em>
        <b>{{ formatPrice(order.payableAmount) }}</b>
      </RouterLink>
    </div>
  </div>
</template>
