<script setup lang="ts">
import { ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import type { InvoiceApplication } from '@geek-mall/api-types'
import { formatCny, invoiceStatusLabel } from '@geek-mall/shared-utils'
import { isLoggedIn, mobileApi } from '../../api'

const rows = ref<InvoiceApplication[]>([])
const error = ref('')
const loading = ref(true)
const signedIn = ref(false)

async function load() {
  signedIn.value = isLoggedIn()
  rows.value = []
  error.value = ''
  loading.value = signedIn.value
  if (!signedIn.value) return
  try {
    rows.value = await mobileApi.request<InvoiceApplication[]>('/api/v1/user/invoices')
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : '发票读取失败'
  } finally {
    loading.value = false
  }
}

function openProfile() {
  uni.switchTab({ url: '/pages/user/user' })
}

onShow(load)
</script>

<template>
  <view class="page invoice-page">
    <view class="card">
      <text class="invoice-title">发票记录</text>
      <text class="muted invoice-meta">查看各子订单的电子发票进度。</text>
      <button v-if="!signedIn" class="btn-primary" @click="openProfile">前往登录</button>
      <text v-else-if="loading" class="invoice-meta" role="status">加载发票记录中…</text>
      <view v-else-if="error">
        <text class="warn invoice-meta" role="alert">{{ error }}</text>
        <button class="btn-primary" @click="load">重试</button>
      </view>
      <text v-else-if="!rows.length" class="invoice-meta muted">暂无发票记录</text>
      <view v-for="row in rows" :key="row.applicationNo" class="invoice-row" data-testid="invoice-suborder">
        <text>{{ row.applicationNo }}</text>
        <text class="invoice-state">{{ invoiceStatusLabel(row.status) }}</text>
        <text class="muted">{{ row.subOrderNo || row.orderNo }} · {{ formatCny(row.amount) }}</text>
      </view>
    </view>
  </view>
</template>

<style scoped>
.invoice-title { font-size: 38rpx; font-weight: 750; }
.invoice-meta { display: block; margin: 16rpx 0; }
.invoice-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8rpx 14rpx; padding: 22rpx 0; border-top: 1rpx solid #dce2e6; overflow-wrap: anywhere; }
.invoice-state { color: #0b6356; font-weight: 700; }
.invoice-row .muted { grid-column: 1 / -1; }
</style>
