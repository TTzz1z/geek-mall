<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type * as EChartsNamespace from 'echarts'
import {
  PhArrowsOut as ArrowsOut,
  PhCaretDown as CaretDown,
  PhLightning as Lightning,
  PhPackage as Package,
  PhPulse as Pulse,
  PhSealWarning as SealWarning,
  PhTrendUp as TrendUp,
  PhWarningCircle as WarningCircle,
  PhHeadset as Headset
} from '@phosphor-icons/vue'
import { getStatusIconSpec } from '@geek-mall/shared-icons'
import { formatNumber, formatShanghaiClock, formatShanghaiDate } from '@geek-mall/shared-utils'
import { opsApi } from './api'

type Overview = Record<string, number>
type CategoryRow = { dimension: string; value: number }
type RiskItem = {
  key: string
  title: string
  hint: string
  value: string
  tone: 'warn' | 'danger' | 'alert'
  cueTone: 'success' | 'warning' | 'danger' | 'info' | 'neutral'
  statusLabel: string
}
type RiskSourceState = {
  status: 'loading' | 'ok' | 'error'
  value: number | null
  lastSuccessAt: string | null
  errorMessage: string | null
}

const trendEl = ref<HTMLElement>()
const categoryEl = ref<HTMLElement>()
const overview = ref<Overview>({})
const categories = ref<CategoryRow[]>([])
const previous = ref<Overview>({})
const referenceDate = ref<string | null>(null)
const referenceOverview = ref<Overview>({})
const metricDate = ref('')
const timezone = ref('Asia/Shanghai')
const dataSource = ref<'LIVE' | 'EMPTY' | 'SEED'>('EMPTY')
const seedExcluded = ref(true)
const rangeDays = ref(7)
const rangeOpen = ref(false)
const rangeOptions = [
  { days: 1, label: '最近 24 小时' },
  { days: 7, label: '最近 7 天' },
  { days: 30, label: '最近 30 天' }
]
const rangeLabel = computed(() => rangeOptions.find(o => o.days === rangeDays.value)?.label || '最近 7 天')
const metricSeries = ref<Array<{ date: string; gmv: number; orders: number; refund: number }>>([])
const updatedAt = ref('同步中')
const lastDashboardSuccessAt = ref<string | null>(null)
const online = ref(true)
const authReady = ref(Boolean(localStorage.getItem('geek.ops.accessToken')))
const loginUser = ref('')
const loginPass = ref('')
const loginError = ref('')
const loggingIn = ref(false)
const adminBase = import.meta.env.VITE_ADMIN_BASE_URL ?? 'http://localhost:8089'

let charts: Array<EChartsNamespace.ECharts | undefined> = []
let timer: number | undefined
let disposed = false
let echartsModulePromise: Promise<typeof EChartsNamespace> | null = null

function loadEcharts(): Promise<typeof EChartsNamespace> {
  if (!echartsModulePromise) {
    echartsModulePromise = import('echarts')
  }
  return echartsModulePromise
}

const CATEGORY_LABELS: Record<string, string> = {
  PHONE: '数码 3C',
  PC: '智能家居',
  ACCESSORY: '极客周边',
  WEARABLE: '其他'
}
const DONUT_COLORS = ['#ff6a2b', '#3b82f6', '#22c55e', '#6b7280']

function money(v: unknown) {
  return formatNumber(v ?? 0, { maximumFractionDigits: 0 })
}

function num(v: unknown) {
  return formatNumber(v ?? 0, { maximumFractionDigits: 0 })
}

function deltaOf(code: string, asRate = false) {
  const cur = Number(overview.value[code])
  const prev = Number(previous.value[code] ?? referenceOverview.value[code])
  if (!Number.isFinite(cur) || !Number.isFinite(prev) || prev === 0) {
    return { text: '暂无对比', tone: 'flat' as const, symbol: '•' }
  }
  const raw = asRate ? (cur - prev) * 100 : ((cur - prev) / Math.abs(prev)) * 100
  const sign = raw > 0 ? '+' : ''
  return {
    text: `${sign}${raw.toFixed(1)}%`,
    tone: raw >= 0 ? ('up' as const) : ('down' as const),
    symbol: raw >= 0 ? '▲' : '▼'
  }
}

const sourceBadgeText = computed(() => {
  if (dataSource.value === 'LIVE') return '实时明细聚合 (LIVE)'
  if (dataSource.value === 'SEED') return '演示基线 (SEED)'
  return '今日暂无实时成交 (EMPTY · 已隔离 SEED 演示数据)'
})

const freshnessSpec = computed(() => {
  if (!online.value) {
    return {
      code: 'OFFLINE',
      text: '主看板 · 离线',
      tone: 'danger' as const,
      icon: getStatusIconSpec('danger')
    }
  }
  if (dataSource.value === 'LIVE') {
    return {
      code: 'LIVE',
      text: sourceBadgeText.value,
      tone: 'success' as const,
      icon: getStatusIconSpec('success')
    }
  }
  if (dataSource.value === 'SEED') {
    return {
      code: 'SEED',
      text: sourceBadgeText.value,
      tone: 'info' as const,
      icon: getStatusIconSpec('info')
    }
  }
  return {
    code: 'EMPTY',
    text: sourceBadgeText.value,
    tone: 'warning' as const,
    icon: getStatusIconSpec('warning')
  }
})

const kpis = computed(() => [
  {
    key: 'GMV',
    label: '实时成交额',
    unit: '元',
    window: `当日 00:00-当前 (${timezone.value})`,
    value: `¥ ${money(overview.value.GMV)}`,
    delta: deltaOf('GMV'),
    compare: referenceDate.value ? `vs ${referenceDate.value}` : 'vs 昨日同期',
    primary: true
  },
  {
    key: 'ORDER_COUNT',
    label: '支付订单数',
    unit: '单',
    window: '当日 · 按 order_no 去重',
    value: num(overview.value.ORDER_COUNT),
    delta: deltaOf('ORDER_COUNT'),
    compare: referenceDate.value ? `vs ${referenceDate.value}` : 'vs 昨日同期',
    primary: false
  },
  {
    key: 'PAID_USERS',
    label: '支付用户数（去重）',
    unit: '人',
    window: '当日 · 按 user_id 去重（≤订单数）',
    value: num(overview.value.PAID_USERS),
    delta: deltaOf('PAID_USERS'),
    compare: referenceDate.value ? `vs ${referenceDate.value}` : 'vs 昨日同期',
    primary: false
  },
  {
    key: 'SETTLEMENT_LINE_COUNT',
    label: '结算明细行数',
    unit: '行',
    window: '当日 · 按 order_item_id 去重',
    value: num(overview.value.SETTLEMENT_LINE_COUNT ?? 0),
    delta: deltaOf('SETTLEMENT_LINE_COUNT'),
    compare: overview.value.PAYABLE_AMOUNT != null ? `净结算 ¥${money(overview.value.PAYABLE_AMOUNT)}` : '当日明细累计',
    primary: false
  }
])

const stockRisk = ref<RiskSourceState>({
  status: 'loading',
  value: null,
  lastSuccessAt: null,
  errorMessage: null
})

const slaRisk = ref<RiskSourceState>({
  status: 'loading',
  value: null,
  lastSuccessAt: null,
  errorMessage: null
})

const risks = computed<RiskItem[]>(() => {
  const ov = overview.value
  const series = metricSeries.value
  const refund = Number(ov.REFUND_AMOUNT ?? series.reduce((s, r) => s + r.refund, 0))
  const gmv = Number(ov.GMV ?? 0)
  const refundRate = gmv > 0 ? refund / gmv : 0

  const stock = stockRisk.value
  const sla = slaRisk.value

  const stockItem: RiskItem =
    stock.status === 'ok'
      ? {
          key: 'stock',
          title: '热销品库存不足',
          hint: `实时聚合 inventory_sku_stock（available≤warning） · 最后成功：${stock.lastSuccessAt}`,
          value: String(stock.value ?? 0),
          tone: (stock.value ?? 0) > 0 ? 'warn' : 'warn',
          cueTone: (stock.value ?? 0) > 0 ? 'warning' : 'success',
          statusLabel: (stock.value ?? 0) > 0 ? '库存预警' : '正常'
        }
      : stock.status === 'error'
        ? {
            key: 'stock',
            title: '热销品库存不足',
            hint: `依赖中断（${stock.errorMessage || '请求失败'}） · 最后成功：${stock.lastSuccessAt ?? '暂无成功记录'}`,
            value: '未知',
            tone: 'danger',
            cueTone: 'danger',
            statusLabel: '依赖中断'
          }
        : {
            key: 'stock',
            title: '热销品库存不足',
            hint: '正在拉取库存聚合…',
            value: '—',
            tone: 'warn',
            cueTone: 'info',
            statusLabel: '同步中'
          }

  const slaItem: RiskItem =
    sla.status === 'ok'
      ? {
          key: 'sla',
          title: '客服响应 SLA 告警',
          hint: `实时聚合 service_ticket（未关闭且超过 sla_due_at） · 最后成功：${sla.lastSuccessAt}`,
          value: String(sla.value ?? 0),
          tone: 'alert',
          cueTone: (sla.value ?? 0) > 0 ? 'warning' : 'success',
          statusLabel: (sla.value ?? 0) > 0 ? '超时告警' : '正常'
        }
      : sla.status === 'error'
        ? {
            key: 'sla',
            title: '客服响应 SLA 告警',
            hint: `依赖中断（${sla.errorMessage || '请求失败'}） · 最后成功：${sla.lastSuccessAt ?? '暂无成功记录'}`,
            value: '未知',
            tone: 'danger',
            cueTone: 'danger',
            statusLabel: '依赖中断'
          }
        : {
            key: 'sla',
            title: '客服响应 SLA 告警',
            hint: '正在拉取工单聚合…',
            value: '—',
            tone: 'alert',
            cueTone: 'info',
            statusLabel: '同步中'
          }

  const refundHigh = refundRate > 0.08
  return [
    stockItem,
    {
      key: 'refund',
      title: '大额或高频退款',
      hint: `当日退款累计 ¥${money(refund)} · 占当日 GMV ${(refundRate * 100).toFixed(1)}%`,
      value: String(Math.max(0, Math.round(refund > 0 ? Math.min(99, refund / 1000) : 0))),
      tone: refundHigh ? 'danger' : 'warn',
      cueTone: refundHigh ? 'danger' : refund > 0 ? 'warning' : 'success',
      statusLabel: refundHigh ? '退款偏高' : '正常'
    },
    slaItem
  ]
})

async function loginAdmin() {
  loggingIn.value = true
  loginError.value = ''
  try {
    if (!loginUser.value.trim() || !loginPass.value) {
      throw new Error('请输入管理员用户名和密码')
    }
    const tokens = await opsApi.request<{ accessToken: string; refreshToken: string }>('/api/v1/auth/login/password', {
      method: 'POST',
      body: JSON.stringify({ username: loginUser.value.trim(), password: loginPass.value })
    })
    localStorage.setItem('geek.ops.accessToken', tokens.accessToken)
    localStorage.setItem('geek.ops.refreshToken', tokens.refreshToken)
    loginPass.value = ''
    authReady.value = true
    await loadDashboard()
  } catch (e) {
    authReady.value = false
    loginError.value = e instanceof Error ? e.message : '登录失败'
  } finally {
    loggingIn.value = false
  }
}

function logoutAdmin() {
  localStorage.removeItem('geek.ops.accessToken')
  localStorage.removeItem('geek.ops.refreshToken')
  authReady.value = false
  online.value = false
}

function isoDaysAgo(days: number) {
  const d = new Date(Date.now() - days * 86_400_000)
  return formatShanghaiDate(d)
}

function yesterdayIso() {
  return isoDaysAgo(1)
}

async function loadLiveRisks() {
  const [stockRes, slaRes] = await Promise.allSettled([
    opsApi.request<{ lowStockSkuCount: number }>('/api/v1/admin/inventory/low-stock-summary'),
    opsApi.request<{ slaBreachCount: number }>('/api/v1/admin/service/sla-breach-summary')
  ])
  const nowStr = formatShanghaiClock(new Date())

  if (stockRes.status === 'fulfilled') {
    stockRisk.value = {
      status: 'ok',
      value: Number(stockRes.value?.lowStockSkuCount ?? 0),
      lastSuccessAt: nowStr,
      errorMessage: null
    }
  } else {
    stockRisk.value = {
      status: 'error',
      value: null,
      lastSuccessAt: stockRisk.value.lastSuccessAt,
      errorMessage: stockRes.reason instanceof Error ? stockRes.reason.message : '依赖异常'
    }
  }

  if (slaRes.status === 'fulfilled') {
    slaRisk.value = {
      status: 'ok',
      value: Number(slaRes.value?.slaBreachCount ?? 0),
      lastSuccessAt: nowStr,
      errorMessage: null
    }
  } else {
    slaRisk.value = {
      status: 'error',
      value: null,
      lastSuccessAt: slaRisk.value.lastSuccessAt,
      errorMessage: slaRes.reason instanceof Error ? slaRes.reason.message : '依赖异常'
    }
  }
}

async function loadPrevious() {
  try {
    const y = referenceDate.value || yesterdayIso()
    const rows = await opsApi.request<Array<{ metricCode: string; dimension: string; metricValue: number }>>(
      `/api/v1/admin/analytics/metrics?from=${y}&to=${y}`
    )
    const map: Overview = {}
    for (const row of rows || []) {
      if (String(row.dimension) === 'ALL') map[String(row.metricCode)] = Number(row.metricValue)
    }
    previous.value = map
  } catch {
    previous.value = {}
  }
}

async function loadTrend() {
  const from = isoDaysAgo(Math.max(0, rangeDays.value - 1))
  const to = isoDaysAgo(0)
  const rows = await opsApi.request<Array<{ metricDate: string; metricCode: string; dimension: string; metricValue: number }>>(
    `/api/v1/admin/analytics/metrics?from=${from}&to=${to}`
  )
  const byDate = new Map<string, { date: string; gmv: number; orders: number; refund: number }>()
  for (const row of rows || []) {
    if (String(row.dimension) !== 'ALL') continue
    const key = String(row.metricDate).slice(0, 10)
    const bucket = byDate.get(key) || { date: key, gmv: 0, orders: 0, refund: 0 }
    const code = String(row.metricCode)
    const val = Number(row.metricValue) || 0
    if (code === 'GMV') bucket.gmv = val
    if (code === 'ORDER_COUNT') bucket.orders = val
    if (code === 'REFUND_AMOUNT') bucket.refund = val
    byDate.set(key, bucket)
  }
  metricSeries.value = [...byDate.values()].sort((a, b) => a.date.localeCompare(b.date))
  await renderTrendSeries(metricSeries.value)
}

async function renderTrendSeries(seriesRows: Array<{ date: string; gmv: number }>) {
  if (!trendEl.value || disposed) return
  const echarts = await loadEcharts()
  if (!trendEl.value || disposed) return
  const chart = charts[0] || echarts.init(trendEl.value)
  if (!charts[0]) charts[0] = chart
  const labels = seriesRows.length ? seriesRows.map(r => r.date.slice(5)) : ['暂无数据']
  const series = seriesRows.length ? seriesRows.map(r => Math.round(Number(r.gmv) / 10000)) : [0]
  chart.setOption({
    grid: { left: 44, right: 18, top: 28, bottom: 36 },
    tooltip: {
      trigger: 'axis',
      backgroundColor: 'rgba(17,24,39,.92)',
      borderColor: '#374151',
      textStyle: { color: '#e5e7eb' }
    },
    xAxis: {
      type: 'category',
      boundaryGap: false,
      data: labels,
      axisLine: { lineStyle: { color: '#2a3441' } },
      axisTick: { show: false },
      axisLabel: { color: '#9ca3af', fontSize: 12 }
    },
    yAxis: {
      type: 'value',
      splitNumber: 4,
      axisLabel: { color: '#9ca3af', fontSize: 12 },
      splitLine: { lineStyle: { color: '#1f2937', type: 'dashed' } }
    },
    series: [{
      type: 'line',
      smooth: true,
      symbol: 'none',
      data: series,
      lineStyle: { color: '#ff6a2b', width: 3 },
      areaStyle: {
        color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
          { offset: 0, color: 'rgba(255,106,43,.35)' },
          { offset: 1, color: 'rgba(255,106,43,0)' }
        ])
      }
    }]
  })
}

async function setRange(days: number) {
  rangeDays.value = days
  rangeOpen.value = false
  try {
    await loadTrend()
  } catch {
    metricSeries.value = []
    await renderTrendSeries([])
  }
}

async function renderCategory(rows: CategoryRow[]) {
  if (!categoryEl.value || disposed) return
  const echarts = await loadEcharts()
  if (!categoryEl.value || disposed) return
  const chart = charts[1] || echarts.init(categoryEl.value)
  if (!charts[1]) charts[1] = chart
  const data = (rows.length ? rows : [
    { dimension: 'PHONE', value: 0 },
    { dimension: 'PC', value: 0 },
    { dimension: 'ACCESSORY', value: 0 },
    { dimension: 'WEARABLE', value: 0 }
  ]).slice(0, 4).map((row, i) => ({
    name: CATEGORY_LABELS[row.dimension] || row.dimension,
    value: Number(row.value) || 0,
    itemStyle: { color: DONUT_COLORS[i % DONUT_COLORS.length] }
  }))
  chart.setOption({
    tooltip: {
      trigger: 'item',
      backgroundColor: 'rgba(17,24,39,.92)',
      borderColor: '#374151',
      textStyle: { color: '#e5e7eb' },
      formatter: '{b}: {c} ({d}%)'
    },
    series: [{
      type: 'pie',
      radius: ['58%', '78%'],
      center: ['50%', '46%'],
      avoidLabelOverlap: true,
      label: { show: false },
      labelLine: { show: false },
      data,
      itemStyle: { borderColor: '#151b22', borderWidth: 3 }
    }],
    graphic: [{
      type: 'text',
      left: 'center',
      top: '42%',
      style: {
        text: `${data.length} 核心品类`,
        fill: '#cbd5e1',
        fontSize: 13,
        fontWeight: 600,
        textAlign: 'center'
      }
    }]
  })
}

async function loadDashboard() {
  if (!localStorage.getItem('geek.ops.accessToken')) {
    authReady.value = false
    online.value = false
    return
  }
  try {
    const data = await opsApi.request<{
      overview: Overview
      categories: CategoryRow[]
      metricDate?: string
      timezone?: string
      dataSource?: 'LIVE' | 'EMPTY' | 'SEED'
      seedExcluded?: boolean
      referenceDate?: string | null
      referenceOverview?: Overview
      updatedAt: string
    }>('/api/v1/admin/analytics/dashboard')
    overview.value = data.overview || {}
    categories.value = data.categories || []
    metricDate.value = data.metricDate || formatShanghaiDate(new Date())
    timezone.value = data.timezone || 'Asia/Shanghai'
    dataSource.value = data.dataSource || (Number(overview.value.ORDER_COUNT ?? 0) > 0 || Number(overview.value.GMV ?? 0) > 0 ? 'LIVE' : 'EMPTY')
    seedExcluded.value = data.seedExcluded ?? true
    referenceDate.value = data.referenceDate ?? null
    referenceOverview.value = data.referenceOverview || {}
    online.value = true
    authReady.value = true
    const formattedTime = formatShanghaiClock(data.updatedAt || Date.now())
    updatedAt.value = formattedTime
    lastDashboardSuccessAt.value = formattedTime
    await Promise.allSettled([renderCategory(categories.value), loadPrevious(), loadTrend(), loadLiveRisks()])
  } catch {
    online.value = false
    updatedAt.value = lastDashboardSuccessAt.value ? `离线（上次成功 ${lastDashboardSuccessAt.value}）` : '离线'
    await loadLiveRisks()
  }
}

function resize() {
  charts.forEach(c => c?.resize())
}

async function fullscreen() {
  if (!document.fullscreenElement) await document.documentElement.requestFullscreen()
  else await document.exitFullscreen()
}

onMounted(async () => {
  disposed = false
  window.addEventListener('resize', resize)
  await loadDashboard()
  timer = window.setInterval(loadDashboard, 10_000)
})

onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('resize', resize)
  if (timer) window.clearInterval(timer)
  charts.forEach(c => c?.dispose())
  charts = []
})
</script>

<template>
  <main class="ops">
    <section v-if="!authReady" class="ops-login" aria-label="驾驶舱管理员登录">
      <h1>GEEK LIVE</h1>
      <p>请使用管理员账号登录后查看经营驾驶舱</p>
      <div class="ops-login-field">
        <label for="ops-login-user">管理员用户名</label>
        <input id="ops-login-user" v-model="loginUser" autocomplete="username" />
      </div>
      <div class="ops-login-field">
        <label for="ops-login-pass">登录密码</label>
        <input id="ops-login-pass" v-model="loginPass" type="password" autocomplete="current-password" />
      </div>
      <button type="button" :disabled="loggingIn" @click="loginAdmin">
        {{ loggingIn ? '登录中…' : '登录' }}
      </button>
      <p v-if="loginError" class="ops-login-error" role="alert">{{ loginError }}</p>
    </section>
    <template v-else>
    <header class="ops-top">
      <div class="ops-brand">
        <span class="ops-logo">GEEK <b>LIVE</b></span>
        <small>极客商城实时经营驾驶舱</small>
      </div>
      <div
        class="ops-live"
        :class="{ offline: !online, empty: online && dataSource === 'EMPTY', seed: online && dataSource === 'SEED' }"
        aria-live="polite"
        data-testid="freshness-badge"
      >
        <i class="ops-dot" aria-hidden="true" />
        <Pulse :size="15" weight="bold" aria-hidden="true" />
        <span class="freshness-cue" aria-hidden="true">{{ freshnessSpec.icon.symbol }}</span>
        <span class="freshness-code">{{ freshnessSpec.code }}</span>
        <span class="freshness-label">{{ freshnessSpec.text }}</span>
        <em v-if="online">{{ updatedAt }} · {{ timezone }}</em>
        <em v-else>{{ updatedAt }}</em>
      </div>
      <nav class="ops-actions" aria-label="驾驶舱控制栏">
        <div class="ops-range-wrap">
          <button type="button" class="ops-range" :aria-expanded="rangeOpen" @click="rangeOpen = !rangeOpen">
            {{ rangeLabel }}
            <CaretDown :size="14" weight="bold" aria-hidden="true" />
          </button>
          <div v-if="rangeOpen" class="ops-range-menu">
            <button
              v-for="opt in rangeOptions"
              :key="opt.days"
              type="button"
              :class="{ active: opt.days === rangeDays }"
              @click="setRange(opt.days)"
            >{{ opt.label }}</button>
          </div>
        </div>
        <button type="button" class="ops-icon ops-logout-btn" aria-label="退出登录" @click="logoutAdmin">退出</button>
        <button type="button" class="ops-icon" aria-label="切换全屏" @click="fullscreen">
          <ArrowsOut :size="18" weight="bold" aria-hidden="true" />
        </button>
      </nav>
    </header>

    <div class="ops-meta-strip">
      <span>统计日期：<b>{{ metricDate || '当日' }}</b>（{{ timezone }} · 当日 00:00-当前）</span>
      <span>口径来源：<b>{{ freshnessSpec.icon.symbol }} {{ sourceBadgeText }}</b></span>
      <span v-if="referenceDate">
        昨日参考（{{ referenceDate }}）：订单 <b>{{ num(referenceOverview.ORDER_COUNT) }}</b> 单
      </span>
    </div>

    <section class="kpi-row" aria-label="核心经营指标">
      <article
        v-for="item in kpis"
        :key="item.key"
        class="kpi-card"
        :class="{ 'is-primary': item.primary }"
        :data-kpi-key="item.key"
      >
        <div class="kpi-head">
          <small>{{ item.label }}</small>
          <span class="kpi-unit">单位：{{ item.unit }}</span>
        </div>
        <strong>{{ item.value }}</strong>
        <footer>
          <span class="kpi-delta" :class="item.delta.tone">
            <span aria-hidden="true">{{ item.delta.symbol }}</span>
            {{ item.delta.text }}
          </span>
          <em>{{ item.window }} · {{ item.compare }}</em>
        </footer>
      </article>
    </section>

    <section class="ops-grid">
      <article class="panel trend-panel">
        <header>
          <h2><TrendUp :size="18" weight="bold" aria-hidden="true" />成交趋势</h2>
          <span>单位：万元 · {{ timezone }}</span>
        </header>
        <div ref="trendEl" class="chart"></div>
      </article>

      <article class="panel category-panel">
        <header>
          <h2><Lightning :size="18" weight="fill" aria-hidden="true" />品类贡献</h2>
          <span>成交指数（{{ dataSource }}）</span>
        </header>
        <div ref="categoryEl" class="chart chart-donut"></div>
        <ul class="cat-legend">
          <li v-for="(row, i) in (categories.length ? categories : [{ dimension: 'PHONE', value: 0 }, { dimension: 'PC', value: 0 }, { dimension: 'ACCESSORY', value: 0 }, { dimension: 'WEARABLE', value: 0 }]).slice(0, 4)" :key="row.dimension">
            <i :style="{ background: DONUT_COLORS[i % DONUT_COLORS.length] }" aria-hidden="true" />
            {{ CATEGORY_LABELS[row.dimension] || row.dimension }}
          </li>
        </ul>
      </article>

      <article class="panel risk-panel">
        <header>
          <h2><WarningCircle :size="18" weight="fill" aria-hidden="true" />风险雷达</h2>
          <span>独立数据源监测</span>
        </header>
        <ul class="risk-list" aria-live="polite">
          <li
            v-for="item in risks"
            :key="item.key"
            :data-risk-key="item.key"
            :class="`tone-${item.tone}`"
          >
            <span class="risk-icon" aria-hidden="true">
              <Package v-if="item.key === 'stock'" :size="18" weight="fill" />
              <SealWarning v-else-if="item.key === 'refund'" :size="18" weight="fill" />
              <Headset v-else :size="18" weight="fill" />
            </span>
            <div class="risk-body">
              <b>
                {{ item.title }}
                <span class="risk-cue-badge" :class="`cue-${item.cueTone}`">
                  <span aria-hidden="true">{{ getStatusIconSpec(item.cueTone).symbol }}</span>
                  {{ item.statusLabel }}
                </span>
              </b>
              <small>{{ item.hint }}</small>
            </div>
            <strong class="risk-value">{{ item.value }}</strong>
          </li>
        </ul>
        <a class="risk-link" :href="`${adminBase}/inventory`" target="_blank" rel="noreferrer">
          查看完整风控报告 →
        </a>
      </article>
    </section>
    </template>
  </main>
</template>
