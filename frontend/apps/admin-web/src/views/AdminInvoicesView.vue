<script setup lang="ts">
import { onMounted, ref } from 'vue'
import type { InvoiceApplication } from '@geek-mall/api-types'
import { formatCny, invoiceStatusLabel } from '@geek-mall/shared-utils'
import { adminApi } from '../api'

type InvoicePage = { page: number; size: number; total: number; rows: InvoiceApplication[] }
const page = ref(1)
const records = ref<InvoiceApplication[]>([])
const hasNext = ref(false)
const loading = ref(true)
const error = ref('')

async function load(next = page.value) {
  loading.value = true
  error.value = ''
  try {
    const result = await adminApi.request<InvoicePage>(`/api/v1/admin/invoices?page=${next}&size=20`)
    records.value = result.rows
    hasNext.value = result.page * result.size < result.total
    page.value = next
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : '发票队列暂不可用'
  } finally {
    loading.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <section class="commerce-page">
    <header class="workspace-heading">
      <div><h2>发票队列</h2><span>按子订单查看模拟电子发票的处理进度。</span></div>
      <button type="button" class="workspace-control" :disabled="loading" @click="load()">刷新</button>
    </header>
    <div class="ops-card" :aria-busy="loading">
      <p v-if="loading" role="status" class="workspace-state">正在加载发票队列…</p>
      <p v-else-if="error" role="alert" class="workspace-state">{{ error }}</p>
      <p v-else-if="!records.length" class="workspace-state" data-testid="empty-state">暂无发票申请</p>
      <div v-if="records.length" class="workspace-scroll">
        <table class="workspace-table native-workspace-table">
          <thead><tr><th scope="col">申请编号</th><th scope="col">子订单</th><th scope="col">金额</th><th scope="col">开票状态</th></tr></thead>
          <tbody>
            <tr v-for="record in records" :key="record.applicationNo">
              <td>{{ record.applicationNo }}</td>
              <td data-testid="invoice-suborder">{{ record.subOrderNo || record.orderNo }}</td>
              <td>{{ formatCny(record.amount) }}</td><td>{{ invoiceStatusLabel(record.status) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="records.length || page > 1" class="workspace-state workspace-controls">
        <button type="button" class="workspace-control" :disabled="loading || page <= 1" @click="load(page - 1)">上一页</button>
        <span>第 {{ page }} 页</span>
        <button type="button" class="workspace-control" :disabled="loading || !hasNext" @click="load(page + 1)">下一页</button>
      </div>
    </div>
  </section>
</template>
