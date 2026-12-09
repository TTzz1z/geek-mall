<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { getCarrierLabel, getCommonStatusMeta } from '@geek-mall/business-enums'
import { renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { formatDateTime } from '@geek-mall/shared-utils'
import { logisticsApi } from '../api/phase4'
import { focusActionable } from '../utils/trade-helpers'

const route = useRoute()
const pkg = ref<any>(null)
const loading = ref(true)
const error = ref('')
const actionError = ref('')
const actionNotice = ref('')
const receiving = ref(false)
const actionErrorRef = ref<HTMLElement | null>(null)
const pkgStatusMeta = computed(() => getCommonStatusMeta(pkg.value?.status))

async function load() {
  loading.value = true
  error.value = ''
  try {
    pkg.value = await logisticsApi.packageDetail(String(route.params.packageNo))
  } catch (e) {
    pkg.value = null
    error.value = e instanceof Error ? e.message : '物流详情加载失败'
  } finally {
    loading.value = false
  }
}

async function receive() {
  if (receiving.value) return
  receiving.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    await logisticsApi.receive(String(route.params.packageNo))
    actionNotice.value = '已确认收货'
    await load()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '确认收货失败'
    await focusActionable(() => actionErrorRef.value)
  } finally {
    receiving.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="account-panel route-page logistics-page">
    <header class="panel-head">
      <div>
        <h1>物流详情</h1>
        <p class="panel-tip">展示当前包裹履约节点与模拟承运轨迹。</p>
      </div>
      <div class="return-links">
        <RouterLink class="account-cta ghost" to="/user/orders">返回订单</RouterLink>
        <RouterLink class="account-cta ghost" to="/search">继续购物</RouterLink>
      </div>
    </header>

    <div v-if="loading" class="account-empty" aria-live="polite">正在加载物流轨迹…</div>
    <div v-else-if="error" class="account-empty" role="alert">
      <p class="inline-error">{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/user/orders">返回订单</RouterLink>
      </div>
    </div>
    <template v-else-if="pkg">
      <article class="aftersale-summary-card">
        <p class="logistics-meta">
          <strong>{{ getCarrierLabel(pkg.carrierCode, '模拟承运') }}</strong>
          <span>运单号：{{ pkg.trackingNo || '—' }}</span>
          <span class="status-pill" :class="[pkgStatusMeta.tone, { closed: pkg.status === 'RECEIVED' }]">
            <span aria-hidden="true">{{ renderStatusBadgeSymbol(pkgStatusMeta.tone) }}</span>
            {{ pkgStatusMeta.label }}
          </span>
        </p>
        <p v-if="actionNotice" class="action-notice" role="status" aria-live="polite">{{ actionNotice }}</p>
        <p v-if="actionError" ref="actionErrorRef" class="inline-error" role="alert" tabindex="-1">{{ actionError }}</p>
        <button
          v-if="pkg.status !== 'RECEIVED'"
          type="button"
          class="account-cta"
          :disabled="receiving"
          @click="receive"
        >
          {{ receiving ? '确认中…' : '确认收货' }}
        </button>
      </article>

      <section class="panel-block">
        <h2>物流轨迹</h2>
        <p v-if="!(pkg.tracks || []).length" class="empty-hint">暂无物流节点记录。</p>
        <ol v-else class="logistics-timeline" aria-live="polite">
          <li v-for="(t, i) in pkg.tracks" :key="i" class="logistics-node">
            <time :datetime="t.occurredAt">{{ formatDateTime(t.occurredAt) }}</time>
            <p>{{ t.detail }}</p>
          </li>
        </ol>
      </section>
    </template>
  </section>
</template>
