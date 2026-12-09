<script setup lang="ts">
import { ElButton } from 'element-plus/es/components/button/index'
import { ElTable, ElTableColumn } from 'element-plus/es/components/table/index'
import { ElLoadingDirective as vLoading } from 'element-plus/es/components/loading/index'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/loading/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { PhArrowsClockwise as ArrowsClockwise } from '@phosphor-icons/vue'
import { adminApi } from '../api'
import { statusTone } from '../status'

interface ReconcileLog {
  id: number
  startedAt?: string | null
  finishedAt?: string | null
  sourceCount?: number | null
  indexedCount?: number | null
  deletedStaleCount?: number | null
  missingCount?: number | null
  staleCount?: number | null
  mismatchCount?: number | null
  indexCount?: number | null
  status?: string | null
  errorMessage?: string | null
}

const logs = ref<ReconcileLog[]>([])
const loading = ref(false)
const running = ref(false)
const loadError = ref('')

const latest = computed(() => logs.value[0])

const missingCount = computed(() => (latest.value ? Number(latest.value.missingCount ?? 0) : null))
const staleCount = computed(() => (latest.value ? Number(latest.value.staleCount ?? 0) : null))
const deletedStaleCount = computed(() => (latest.value ? Number(latest.value.deletedStaleCount ?? 0) : null))
const mismatchCount = computed(() => {
  if (!latest.value) return null
  if (latest.value.mismatchCount != null) return Number(latest.value.mismatchCount)
  return Number(latest.value.missingCount ?? 0) + Number(latest.value.staleCount ?? 0)
})
const sourceCount = computed(() => (latest.value ? Number(latest.value.sourceCount ?? 0) : null))
const activeIndexCount = computed(() => {
  if (!latest.value) return null
  return Number(latest.value.indexCount ?? latest.value.indexedCount ?? 0)
})

const healthLabel = computed(() => {
  if (loadError.value) return '依赖异常'
  if (!latest.value) return '暂无记录'
  if (latest.value.status === 'SUCCESS') return '健康'
  if (latest.value.status === 'RUNNING') return '对账中'
  return '异常'
})

const healthTone = computed(() => {
  if (loadError.value) return 'danger'
  if (!latest.value) return 'neutral'
  if (latest.value.status === 'SUCCESS') return 'success'
  if (latest.value.status === 'RUNNING') return 'warning'
  return 'danger'
})

const healthSub = computed(() => {
  if (loadError.value) return loadError.value
  if (!latest.value) return '请执行全量对账初始化索引基线'
  const t = formatClock(latest.value.finishedAt || latest.value.startedAt)
  if (latest.value.status === 'SUCCESS') return `${t} 完成`
  if (latest.value.status === 'RUNNING') return `${t} 进行中`
  return latest.value.errorMessage ? `${t} 失败：${latest.value.errorMessage}` : `${t} 失败`
})

const diffSub = computed(() => {
  if (loadError.value) return '对账流水加载失败，无法核验集合差异'
  if (!latest.value || mismatchCount.value === null) return '暂无对账记录'
  const parts = [
    `缺失补建 ${fmtNum(missingCount.value)}`,
    `失效清理 ${fmtNum(deletedStaleCount.value)}/${fmtNum(staleCount.value)}`
  ]
  if (sourceCount.value === 0) {
    return `主库无在售商品 · ${parts.join(' · ')} · 索引 ${fmtNum(activeIndexCount.value)}`
  }
  if (mismatchCount.value === 0) {
    return `ID 集合一致 · ${parts.join(' · ')} · 索引 ${fmtNum(activeIndexCount.value)}`
  }
  return `${parts.join(' · ')} · 在售 ${fmtNum(sourceCount.value)} / 索引 ${fmtNum(activeIndexCount.value)}`
})

function pad(n: number) {
  return String(n).padStart(2, '0')
}

function formatClock(value?: string | null, withSeconds = false) {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  const base = `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
  return withSeconds ? `${base}:${pad(d.getSeconds())}` : base
}

function fmtNum(value: unknown) {
  const n = Number(value ?? 0)
  return Number.isFinite(n) ? n.toLocaleString('en-US') : '0'
}

function rowMismatch(row: ReconcileLog) {
  if (row.mismatchCount != null) return Number(row.mismatchCount)
  return Number(row.missingCount ?? 0) + Number(row.staleCount ?? 0)
}

function statusText(code?: string | null) {
  if (code === 'SUCCESS') return '成功'
  if (code === 'FAILED') return '失败'
  if (code === 'RUNNING') return '进行中'
  return code || '—'
}

function durationText(row: ReconcileLog) {
  if (!row?.startedAt || !row?.finishedAt) return row?.status === 'RUNNING' ? '…' : '—'
  const ms = new Date(row.finishedAt).getTime() - new Date(row.startedAt).getTime()
  if (!Number.isFinite(ms) || ms < 0) return '—'
  if (ms < 1000) return `${ms}ms`
  return `${Math.round(ms / 1000)}s`
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    logs.value = await adminApi.request<ReconcileLog[]>('/api/v1/admin/search/reconciliations')
  } catch (e) {
    const msg = e instanceof Error ? e.message : '加载失败'
    loadError.value = msg
    ElMessage.error(msg)
  } finally {
    loading.value = false
  }
}

async function reindex() {
  running.value = true
  try {
    const r = await adminApi.request<any>('/api/v1/admin/search/reindex', { method: 'POST' })
    ElMessage.success(
      `索引对账完成：在售 ${r.sourceCount}，补建 ${r.missingCount ?? 0}，失效清理 ${r.deletedStaleCount ?? 0}，索引现存 ${r.indexCount ?? r.indexedCount}`
    )
    await load()
  } catch (e) {
    const msg = e instanceof Error ? e.message : '补偿失败'
    loadError.value = msg
    ElMessage.error(msg)
  } finally {
    running.value = false
  }
}

async function replay() {
  try {
    const r = await adminApi.request<any>('/api/v1/admin/search/dead-letters/replay', { method: 'POST' })
    ElMessage.success(`已重放 ${r.replayed} 条死信`)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '重放失败')
  }
}

onMounted(() => { load().catch(() => {}) })
</script>

<template>
  <section class="commerce-page search-ops-page" v-loading="loading">
    <header class="search-ops-heading">
      <h2>搜索运维</h2>
      <div class="search-ops-heading-actions">
        <el-button class="search-ops-refresh" @click="load">
          <ArrowsClockwise :size="15" weight="bold" />
          刷新数据
        </el-button>
        <el-button @click="replay">重放死信</el-button>
      </div>
    </header>

    <div class="search-ops-section-head">
      <div>
        <p>SEARCH RELIABILITY</p>
        <h3>搜索索引与补偿同步</h3>
      </div>
      <el-button type="primary" :loading="running" @click="reindex">执行全量对账</el-button>
    </div>

    <div v-if="loadError" class="ops-card search-ops-error" role="alert">
      <strong>依赖异常：</strong>
      <span>{{ loadError }}</span>
      <el-button size="small" @click="load">重试</el-button>
    </div>

    <div class="search-ops-kpis">
      <article class="search-ops-kpi" :class="`accent-${healthTone}`">
        <small>最近对账状态</small>
        <strong :class="`tone-${healthTone}`">{{ healthLabel }}</strong>
        <span>{{ healthSub }}</span>
      </article>
      <article class="search-ops-kpi">
        <small>ID 集合差异</small>
        <strong>{{ mismatchCount === null ? '—' : fmtNum(mismatchCount) }}</strong>
        <span>{{ diffSub }}</span>
      </article>
      <article class="search-ops-kpi">
        <small>生效索引文档数</small>
        <strong :class="sourceCount === 0 ? 'tone-warning' : 'tone-success'">
          {{ loadError ? '—' : (activeIndexCount === null ? '—' : fmtNum(activeIndexCount)) }}
        </strong>
        <span>{{ sourceCount === 0 ? '主库无在售商品（仅保留在售索引）' : 'Aliases 原子切换 · Binlog → ES' }}</span>
      </article>
    </div>

    <div class="ops-card search-ops-log">
      <header class="search-ops-log-head">
        <h3>对账流水日志 (ID Set Reconciliation)</h3>
      </header>
      <el-table :data="logs" class="workspace-table" :empty-text="loadError ? '对账服务依赖异常，请重试' : '暂无对账记录'">
        <el-table-column label="开始时间" min-width="140">
          <template #default="{ row }">
            <span class="mono">{{ formatClock(row.startedAt, true) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="结束时间" min-width="140">
          <template #default="{ row }">
            <span class="mono">{{ formatClock(row.finishedAt, true) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="主库在售" min-width="100" align="right">
          <template #default="{ row }">
            <span class="mono">{{ fmtNum(row.sourceCount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="生效索引" min-width="100" align="right">
          <template #default="{ row }">
            <span class="mono">{{ fmtNum(row.indexCount ?? row.indexedCount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="缺失补建" min-width="100" align="right">
          <template #default="{ row }">
            <span class="mono">{{ fmtNum(row.missingCount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="失效清理" min-width="110" align="right">
          <template #default="{ row }">
            <span class="mono">{{ fmtNum(row.deletedStaleCount) }} / {{ fmtNum(row.staleCount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="集合差异" min-width="100" align="right">
          <template #default="{ row }">
            <span class="mono">{{ fmtNum(rowMismatch(row)) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <span class="status-badge" :class="`tone-${statusTone(row.status)}`">{{ statusText(row.status) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="90" align="right">
          <template #default="{ row }">
            <span class="mono">{{ durationText(row) }}</span>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </section>
</template>

<style scoped>
.search-ops-error {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 16px;
  border: 1px solid #fecaca;
  background: #fef2f2;
  color: #b91c1c;
  border-radius: 10px;
  font-size: 13px;
}
.search-ops-error span {
  flex: 1;
}
</style>
