<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { formatDateTime } from '@geek-mall/shared-utils'
import { adminApi } from '../api'

type Conversion = {
  date: string; metricCode: string; experimentCode?: string; variantCode?: string
  numerator: number; denominator: number; rate: number | null; provisional: boolean
}
type Report = { asOf: string; dataSource: string; rows: Conversion[] }
const utcDay = (date: Date) => date.toISOString().slice(0, 10)
const today = new Date()
const from = ref(utcDay(new Date(today.getTime() - 6 * 86_400_000)))
const to = ref(utcDay(today))
const report = ref<Report>()
const loading = ref(true)
const failure = ref('')
const cohorts = computed(() => report.value?.rows ?? [])
const summaries = [
  { code: 'AI_CONVERT_RATE', label: 'AI 导购支付转化' },
  { code: 'AB_PAID_CONVERT_RATE', label: 'A/B 支付转化' }
]
const percent = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 2 })

async function load() {
  loading.value = true
  failure.value = ''
  try {
    report.value = await adminApi.request<Report>(`/api/v1/admin/analytics/conversion?${new URLSearchParams({ from: from.value, to: to.value })}`)
  } catch (reason) {
    failure.value = reason instanceof Error ? reason.message : '转化数据暂不可用'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="ops-card workspace-state conversion-panel" aria-labelledby="conversion-title" :aria-busy="loading">
    <header class="workspace-heading">
      <div><h2 id="conversion-title">支付转化</h2><span>按 UTC 首次曝光或完成导购的日期查看。</span></div>
      <form class="workspace-controls" @submit.prevent="load">
        <label>开始日期<input v-model="from" type="date" class="workspace-control" required :max="to" /></label>
        <label>结束日期<input v-model="to" type="date" class="workspace-control" required :min="from" /></label>
        <button type="submit" class="workspace-control" :disabled="loading">查询转化</button>
      </form>
    </header>
    <p v-if="loading && !report" role="status">正在加载转化数据…</p>
    <p v-if="failure" role="alert">{{ report ? '数据暂未更新，显示上次成功结果。' : failure }}</p>
    <p v-if="report" class="conversion-source">{{ report.dataSource }} · {{ formatDateTime(report.asOf) }}</p>
    <div class="conversion-grid">
      <article v-for="metric in summaries" :key="metric.code" data-testid="conversion-metric" :data-metric-code="metric.code">
        <h3>{{ metric.label }}</h3>
        <template v-if="cohorts.some(row => row.metricCode === metric.code)">
          <div v-for="row in cohorts.filter(item => item.metricCode === metric.code)"
               :key="[row.date, row.experimentCode, row.variantCode].join(':')" class="conversion-row">
            <span>{{ row.date }} <small v-if="row.experimentCode">{{ row.experimentCode }} / {{ row.variantCode }}</small></span>
            <strong>{{ row.rate === null ? '—' : percent.format(row.rate) }}</strong>
            <span>{{ row.numerator }} / {{ row.denominator }} 人</span>
            <span v-if="row.provisional" class="status-badge tone-warning">暂定</span>
          </div>
        </template>
        <p v-else>{{ loading ? '加载中…' : '暂无符合条件的转化记录' }}</p>
      </article>
    </div>
  </section>
</template>
