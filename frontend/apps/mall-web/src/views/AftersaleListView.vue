<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { getAftersaleStatusMeta, getAftersaleTypeLabel } from '@geek-mall/business-enums'
import { renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { formatCny, formatDateTime } from '@geek-mall/shared-utils'
import { aftersaleApi } from '../api/phase4'

const rows = ref<any[]>([])
const loading = ref(true)
const error = ref('')

function statusMeta(status: string) {
  return getAftersaleStatusMeta(status)
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await aftersaleApi.list()
    rows.value = Array.isArray(data) ? data : []
  } catch (e) {
    error.value = e instanceof Error ? e.message : '售后列表加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="account-panel route-page aftersale-list-page">
    <header class="panel-head">
      <div>
        <h1>售后服务</h1>
        <p class="panel-tip">退货退款、换货、维修与平台仲裁记录（演示流程，不发生真实银行资金划转）。</p>
      </div>
      <RouterLink class="account-cta ghost" to="/user/orders">查看订单</RouterLink>
    </header>

    <div v-if="loading" class="account-empty" aria-live="polite">正在载入售后记录…</div>
    <div v-else-if="error" class="account-empty" role="alert">
      <p class="inline-error">{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/user/orders">返回订单</RouterLink>
      </div>
    </div>
    <div v-else-if="!rows.length" class="account-empty soft">
      <h3>暂无售后记录</h3>
      <p>已支付或已完成的订单可在订单详情页发起售后申请。</p>
      <div class="return-links">
        <RouterLink class="account-cta" to="/user/orders">去订单列表</RouterLink>
        <RouterLink class="account-cta ghost" to="/search">继续购物</RouterLink>
      </div>
    </div>
    <div v-else class="table-scroll" aria-live="polite">
      <table class="mall-table">
        <thead>
          <tr>
            <th scope="col">售后单号</th>
            <th scope="col">订单号</th>
            <th scope="col">类型</th>
            <th scope="col">状态</th>
            <th scope="col">申请金额</th>
            <th scope="col">批准 / 实退金额</th>
            <th scope="col">申请时间</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.aftersaleNo" :class="{ 'row-closed': statusMeta(row.status).isClosed }">
            <td>
              <RouterLink :to="`/user/aftersales/${row.aftersaleNo}`" class="text-link">
                {{ row.aftersaleNo }}
              </RouterLink>
            </td>
            <td>
              <RouterLink :to="`/user/orders/${row.orderNo}`" class="text-link">
                {{ row.orderNo }}
              </RouterLink>
            </td>
            <td>{{ getAftersaleTypeLabel(row.type) }}</td>
            <td>
              <span class="status-pill" :class="[statusMeta(row.status).tone, { closed: statusMeta(row.status).isClosed }]">
                <span aria-hidden="true">{{ renderStatusBadgeSymbol(statusMeta(row.status).tone) }}</span>
                {{ statusMeta(row.status).mallLabel }}
              </span>
            </td>
            <td>{{ formatCny(row.requestedAmount) }}</td>
            <td>{{ formatCny(row.actualRefundAmount ?? row.approvedAmount) }}</td>
            <td>{{ formatDateTime(row.createdAt) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
