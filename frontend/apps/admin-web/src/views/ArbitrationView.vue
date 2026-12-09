<script setup lang="ts">
import { ElButton } from 'element-plus/es/components/button/index'
import { ElDialog } from 'element-plus/es/components/dialog/index'
import { ElLoadingDirective as vLoading } from 'element-plus/es/components/loading/index'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/loading/style/css'
import 'element-plus/es/components/message/style/css'
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { adminApi } from '../api'
import {
  formatAdminTime,
  formatCny,
  getAftersaleStatusMeta,
  getAftersaleTypeLabel,
  getArbitrationStatusMeta,
  getStatusIconSpec
} from '../status'

type ArbitrationRow = {
  id: number
  aftersaleNo: string
  orderNo: string
  type: string
  status: string
  aftersaleStatus: string
  reason: string
  requestedAmount?: number
  decision?: string
  decisionReason?: string
  createdAt?: string
}

const rows = ref<ArbitrationRow[]>([])
const loading = ref(true)
const loadError = ref('')
const statusFilter = ref<'PENDING' | 'DECIDED' | 'ALL'>('PENDING')
const searchKeyword = ref('')
const currentPage = ref(1)
const pageSize = 8
const liveAnnouncement = ref('')

const detailOpen = ref(false)
const detailRow = ref<ArbitrationRow | null>(null)

const decideId = ref(0)
const decision = ref<'APPROVED' | 'REJECTED'>('APPROVED')
const reason = ref('平台核实凭证后支持用户诉求')
const deciding = ref(false)

const confirmState = reactive({
  open: false,
  targetLabel: '',
  outcomeText: '',
  targetId: 0
})

const selectedRow = computed(() => rows.value.find((r) => r.id === decideId.value) ?? null)

const filteredRows = computed(() => {
  const q = searchKeyword.value.trim().toLowerCase()
  return rows.value.filter((row) => {
    if (!q) return true
    return [
      getAftersaleTypeLabel(row.type),
      getArbitrationStatusMeta(row.status).label,
      row.reason,
      row.decisionReason,
      row.aftersaleNo,
      row.orderNo,
      String(row.id)
    ].some((v) => String(v ?? '').toLowerCase().includes(q))
  })
})

const totalPages = computed(() => Math.max(1, Math.ceil(filteredRows.value.length / pageSize)))
const pagedRows = computed(() => {
  const page = Math.min(Math.max(1, currentPage.value), totalPages.value)
  const start = (page - 1) * pageSize
  return filteredRows.value.slice(start, start + pageSize)
})

function badgeIcon(tone: string) {
  return getStatusIconSpec(tone)
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    rows.value = await adminApi.request<ArbitrationRow[]>(
      `/api/v1/admin/arbitrations?status=${encodeURIComponent(statusFilter.value)}`
    )
    if (currentPage.value > totalPages.value) currentPage.value = totalPages.value
    liveAnnouncement.value = `仲裁队列已刷新，共 ${rows.value.length} 条记录`
  } catch (e) {
    rows.value = []
    loadError.value = e instanceof Error ? e.message : '加载仲裁列表失败'
    ElMessage.error(loadError.value)
  } finally {
    loading.value = false
  }
}

function onStatusChange() {
  currentPage.value = 1
  load()
}

function openDetail(row: ArbitrationRow) {
  detailRow.value = row
  detailOpen.value = true
}

function pick(row: ArbitrationRow) {
  decideId.value = row.id
  reason.value = row.reason ? `核实申请原因（${row.reason}）后裁决` : '平台核实后裁决'
  liveAnnouncement.value = `已选中待裁决案件：${getAftersaleTypeLabel(row.type)}（售后单 ${row.aftersaleNo}）`
}

function requestDecideConfirm() {
  if (!decideId.value) {
    ElMessage.warning('请先选择或输入仲裁 ID')
    return
  }
  if (!reason.value.trim()) {
    ElMessage.warning('请填写裁决理由')
    return
  }
  const target = selectedRow.value
  confirmState.targetId = decideId.value
  confirmState.targetLabel = target
    ? `仲裁单 #${target.id}（售后单 ${target.aftersaleNo} · 订单 ${target.orderNo} · ${getAftersaleTypeLabel(target.type)}）`
    : `仲裁单 #${decideId.value}`
  confirmState.outcomeText =
    decision.value === 'APPROVED'
      ? `裁决结果：支持用户（理由：“${reason.value.trim()}”）。提交后将按售后类型推进退款/完成闭环。`
      : `裁决结果：驳回诉求（理由：“${reason.value.trim()}”）。提交后将维持驳回结论并结束本次仲裁。`
  confirmState.open = true
}

async function confirmDecide() {
  deciding.value = true
  try {
    await adminApi.request(
      `/api/v1/admin/arbitrations/${confirmState.targetId}/decide?decision=${decision.value}&reason=${encodeURIComponent(reason.value.trim())}`,
      { method: 'POST' }
    )
    ElMessage.success('裁决已提交')
    liveAnnouncement.value = `仲裁单 #${confirmState.targetId} 裁决已提交`
    confirmState.open = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '裁决失败')
  } finally {
    deciding.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="admin-page arbitration-page">
    <p class="sr-only" aria-live="polite">{{ liveAnnouncement }}</p>

    <header class="arb-head">
      <div>
        <h1>平台仲裁队列</h1>
        <p>查看待裁决售后仲裁；支持用户将按售后类型推进退款闭环，所有裁决均需二次确认。</p>
      </div>
      <div class="arb-filters">
        <div class="field-group">
          <label for="arb-status-filter">队列状态</label>
          <select id="arb-status-filter" v-model="statusFilter" @change="onStatusChange">
            <option value="PENDING">待仲裁</option>
            <option value="DECIDED">已裁决</option>
            <option value="ALL">全部仲裁</option>
          </select>
        </div>
        <div class="field-group">
          <label for="arb-keyword-filter">搜索关键词</label>
          <input
            id="arb-keyword-filter"
            v-model="searchKeyword"
            type="search"
            placeholder="搜索原因、售后单或订单号"
            @input="currentPage = 1"
          />
        </div>
        <button type="button" @click="load">刷新</button>
      </div>
    </header>

    <div v-if="loadError" class="fulfillment-error-banner" role="alert">
      <div>
        <strong>仲裁列表加载失败</strong>
        <span>{{ loadError }}</span>
      </div>
      <button type="button" class="fulfillment-retry-btn" @click="load">重新加载</button>
    </div>

    <div class="arb-table-wrap" v-loading="loading">
      <table class="arb-table">
        <thead>
          <tr>
            <th>售后类型</th>
            <th>申请原因</th>
            <th>仲裁状态</th>
            <th>售后进度</th>
            <th>申请金额</th>
            <th>创建时间</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="!pagedRows.length">
            <td colspan="7">暂无匹配的仲裁记录</td>
          </tr>
          <tr v-for="row in pagedRows" :key="row.id">
            <td>{{ getAftersaleTypeLabel(row.type) }}</td>
            <td class="reason">{{ row.reason || '—' }}</td>
            <td>
              <span class="status-badge" :class="`tone-${getArbitrationStatusMeta(row.status).tone}`">
                <span class="badge-symbol" aria-hidden="true">{{ badgeIcon(getArbitrationStatusMeta(row.status).tone).symbol }}</span>
                {{ getArbitrationStatusMeta(row.status).label }}
              </span>
            </td>
            <td>{{ getAftersaleStatusMeta(row.aftersaleStatus).label }}</td>
            <td class="mono">{{ formatCny(row.requestedAmount) }}</td>
            <td>{{ formatAdminTime(row.createdAt) }}</td>
            <td>
              <div class="row-actions">
                <button type="button" class="link" @click="openDetail(row)">查看详情</button>
                <button v-if="row.status === 'PENDING'" type="button" class="link" @click="pick(row)">选中裁决</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <nav v-if="filteredRows.length > pageSize" class="fulfillment-pagination" aria-label="仲裁分页">
      <span>第 {{ currentPage }} / {{ totalPages }} 页 · 共 {{ filteredRows.length }} 条</span>
      <div class="pagination-btns">
        <button type="button" :disabled="currentPage <= 1" @click="currentPage -= 1">上一页</button>
        <button type="button" :disabled="currentPage >= totalPages" @click="currentPage += 1">下一页</button>
      </div>
    </nav>

    <form class="arb-form" @submit.prevent="requestDecideConfirm">
      <h2>提交裁决</h2>
      <label for="arb-decide-id">仲裁 ID <input id="arb-decide-id" v-model.number="decideId" type="number" required /></label>
      <label for="arb-decide-result">裁决结果
        <select id="arb-decide-result" v-model="decision">
          <option value="APPROVED">支持用户</option>
          <option value="REJECTED">驳回诉求</option>
        </select>
      </label>
      <label for="arb-decide-reason">裁决理由 <input id="arb-decide-reason" v-model="reason" required /></label>
      <button type="submit" :disabled="deciding">{{ deciding ? '提交中…' : '下一步：确认裁决' }}</button>
    </form>

    <el-dialog v-model="detailOpen" title="仲裁单内部详情" width="520px">
      <dl v-if="detailRow" class="detail-kv">
        <dt>仲裁 ID</dt><dd class="mono">#{{ detailRow.id }}</dd>
        <dt>售后单号</dt><dd class="mono">{{ detailRow.aftersaleNo }}</dd>
        <dt>关联订单号</dt><dd class="mono">{{ detailRow.orderNo }}</dd>
        <dt>售后类型</dt><dd>{{ getAftersaleTypeLabel(detailRow.type) }} ({{ detailRow.type }})</dd>
        <dt>仲裁状态</dt><dd>{{ getArbitrationStatusMeta(detailRow.status).label }}</dd>
        <dt>售后状态</dt><dd>{{ getAftersaleStatusMeta(detailRow.aftersaleStatus).label }}</dd>
        <dt>申请金额</dt><dd class="mono">{{ formatCny(detailRow.requestedAmount) }}</dd>
        <dt>申请原因</dt><dd>{{ detailRow.reason || '—' }}</dd>
        <dt>裁决结论</dt><dd>{{ detailRow.decision ? getArbitrationStatusMeta(detailRow.decision).label : '待裁决' }} {{ detailRow.decisionReason ? `· ${detailRow.decisionReason}` : '' }}</dd>
      </dl>
      <template #footer>
        <el-button @click="detailOpen = false">关闭</el-button>
      </template>
    </el-dialog>

    <div
      v-if="confirmState.open"
      class="fulfillment-confirm-backdrop"
      role="alertdialog"
      aria-modal="true"
      aria-labelledby="arb-confirm-title"
    >
      <div class="fulfillment-confirm-box">
        <h3 id="arb-confirm-title">确认提交平台仲裁裁决</h3>
        <p class="confirm-target"><strong>操作对象：</strong>{{ confirmState.targetLabel }}</p>
        <p class="confirm-outcome"><strong>预期结果：</strong>{{ confirmState.outcomeText }}</p>
        <div class="confirm-actions">
          <button type="button" class="confirm-cancel-btn" :disabled="deciding" @click="confirmState.open = false">取消</button>
          <button type="button" class="confirm-submit-btn danger" :disabled="deciding" @click="confirmDecide">
            {{ deciding ? '提交中…' : '确认提交裁决' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.arb-head { display: flex; justify-content: space-between; gap: 16px; align-items: end; margin-bottom: 16px; flex-wrap: wrap; }
.arb-head h1 { margin: 0 0 6px; font-size: 22px; color: #111827; }
.arb-head p { margin: 0; color: #4b5563; }
.arb-filters { display: flex; gap: 10px; align-items: end; flex-wrap: wrap; }
.arb-table-wrap { overflow: auto; background: #fff; border: 1px solid #e5e7eb; border-radius: 10px; }
.arb-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.arb-table th, .arb-table td { padding: 10px 12px; border-bottom: 1px solid #f3f4f6; text-align: left; }
.arb-table .reason { max-width: 240px; }
.arb-table .link { border: 0; background: transparent; color: #c2410c; cursor: pointer; font-weight: 600; }
.arb-form { margin-top: 18px; display: grid; gap: 10px; max-width: 480px; padding: 16px; background: #fff; border: 1px solid #e5e7eb; border-radius: 10px; }
.arb-form h2 { margin: 0; font-size: 16px; }
.arb-form label { display: grid; gap: 6px; font-size: 13px; font-weight: 600; color: #374151; }
.arb-form input, .arb-form select, .arb-filters select, .arb-filters input, .arb-filters button, .arb-form button {
  min-height: 36px; padding: 0 10px; border: 1px solid #d1d5db; border-radius: 8px; background: #fff;
}
.arb-form button { background: #111827; color: #fff; border-color: #111827; cursor: pointer; font-weight: 600; }
</style>
