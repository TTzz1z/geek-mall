<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { getAftersaleStatusMeta, getAftersaleTypeLabel } from '@geek-mall/business-enums'
import { renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { aftersaleTimeline, formatCny, formatDateTime, newUuid } from '@geek-mall/shared-utils'
import { aftersaleApi } from '../api/phase4'
import { focusActionable } from '../utils/trade-helpers'

const route = useRoute()
const detail = ref<any>(null)
const loading = ref(true)
const error = ref('')
const actionError = ref('')
const actionNotice = ref('')
const acting = ref(false)
const trackingNo = ref('')
const carrierCode = ref('')
const workflow = computed(() => aftersaleTimeline(detail.value ?? {}))
let receiptKey = newUuid()
let returnAttempt: { signature: string; key: string } | undefined
async function confirmReceipt() {
  if (acting.value || detail.value?.workflowStage !== 'OUTBOUND_SHIPPED') return
  acting.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    await aftersaleApi.confirmReceipt(String(route.params.no), receiptKey)
    receiptKey = newUuid()
    actionNotice.value = '已确认收到售后寄回商品'
    await load()
  } catch (reason) {
    actionError.value = reason instanceof Error ? reason.message : '确认收货失败'
  } finally {
    acting.value = false
  }
}
const arbitrationReason = ref('')
const trackingInputRef = ref<HTMLInputElement | null>(null)
const actionErrorRef = ref<HTMLElement | null>(null)

const detailStatus = computed(() => getAftersaleStatusMeta(detail.value?.status))
const isClosed = computed(() => detailStatus.value.isClosed)
const detailTypeLabel = computed(() => {
  const code = String(detail.value?.type ?? '')
  const base = getAftersaleTypeLabel(code)
  return code === 'EXCHANGE' || code === 'REPAIR' ? `${base}（演示）` : base
})
const returnTrackingLog = computed(() => {
  const logs = (detail.value?.logs ?? []) as Array<Record<string, any>>
  return logs.find(l => l.toStatus === 'RETURNING' && l.reason) ?? null
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    detail.value = await aftersaleApi.detail(String(route.params.no))
  } catch (e) {
    detail.value = null
    error.value = e instanceof Error ? e.message : '售后详情加载失败'
  } finally {
    loading.value = false
  }
}

async function submitReturn() {
  const no = trackingNo.value.trim()
  if (!no) {
    actionError.value = '请先填写回寄物流单号'
    await focusActionable(() => trackingInputRef.value, () => actionErrorRef.value)
    return
  }
  acting.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    const caseNo = String(route.params.no)
    const carrier = carrierCode.value.trim()
    if (detail.value?.workflowStage === 'AWAITING_RETURN') {
      if (!carrier) throw new Error('请填写承运商代码')
      const signature = JSON.stringify([caseNo, carrier, no])
      if (returnAttempt?.signature !== signature) returnAttempt = { signature, key: newUuid() }
      await aftersaleApi.returnLogistics(caseNo, no, carrier, returnAttempt.key)
      returnAttempt = undefined
    } else {
      await aftersaleApi.returnLogistics(caseNo, no)
    }
    trackingNo.value = ''
    actionNotice.value = '已提交回寄物流单号'
    await load()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '提交回寄物流失败'
    await focusActionable(() => actionErrorRef.value)
  } finally {
    acting.value = false
  }
}

async function cancelAftersale() {
  acting.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    await aftersaleApi.cancel(String(route.params.no))
    actionNotice.value = '已撤回售后申请'
    await load()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '取消售后失败'
    await focusActionable(() => actionErrorRef.value)
  } finally {
    acting.value = false
  }
}

async function requestArbitration() {
  const reason = arbitrationReason.value.trim() || '申请平台介入复核'
  acting.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    await aftersaleApi.arbitration(String(route.params.no), reason)
    arbitrationReason.value = ''
    actionNotice.value = '已提交平台仲裁申请'
    await load()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '发起仲裁失败'
    await focusActionable(() => actionErrorRef.value)
  } finally {
    acting.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="account-panel route-page aftersale-detail-page">
    <header class="panel-head">
      <div>
        <h1>售后详情</h1>
        <p class="panel-tip">演示边界说明：退款到账、仓库验收、换货与维修均为平台演示闭环，不涉及真实银行打款或真实物流承运。</p>
      </div>
      <div class="return-links">
        <RouterLink class="account-cta ghost" to="/user/aftersales">返回列表</RouterLink>
        <RouterLink v-if="detail?.orderNo" class="account-cta ghost" :to="`/user/orders/${detail.orderNo}`">返回订单</RouterLink>
        <RouterLink class="account-cta ghost" to="/search">继续购物</RouterLink>
      </div>
    </header>

    <div v-if="loading" class="account-empty" aria-live="polite">正在载入售后详情…</div>
    <div v-else-if="error" class="account-empty" role="alert">
      <p class="inline-error">{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/user/aftersales">返回售后列表</RouterLink>
      </div>
    </div>
    <template v-else-if="detail">
      <article class="aftersale-summary-card">
        <div class="aftersale-summary-head">
          <div>
            <small>售后单号 {{ detail.aftersaleNo }}</small>
            <h2>{{ detailTypeLabel }}</h2>
          </div>
          <span class="status-pill" :class="[detailStatus.tone, { closed: isClosed }]">
            <span aria-hidden="true">{{ renderStatusBadgeSymbol(detailStatus.tone) }}</span>
            {{ detailStatus.mallLabel }}
          </span>
        </div>

        <p v-if="isClosed" class="aftersale-closed-banner">
          该售后单处于终态（{{ detailStatus.mallLabel }}），已关闭后续操作。
        </p>

        <dl class="aftersale-meta-grid">
          <div>
            <dt>关联订单</dt>
            <dd><RouterLink :to="`/user/orders/${detail.orderNo}`" class="text-link">{{ detail.orderNo }}</RouterLink></dd>
          </div>
          <div><dt>售后数量</dt><dd>{{ detail.quantity ?? '—' }}</dd></div>
          <div><dt>申请金额</dt><dd>{{ formatCny(detail.requestedAmount) }}</dd></div>
          <div><dt>系统试算参考</dt><dd>{{ formatCny(detail.estimatedAmount ?? detail.requestedAmount) }}</dd></div>
          <div><dt>商家审批金额</dt><dd>{{ formatCny(detail.approvedAmount) }}</dd></div>
          <div><dt>模拟实退金额</dt><dd>{{ formatCny(detail.actualRefundAmount ?? detail.approvedAmount) }}</dd></div>
          <div><dt>申请原因</dt><dd>{{ detail.reason || '—' }}</dd></div>
          <div v-if="detail.approveReason"><dt>审批调额说明</dt><dd>{{ detail.approveReason }}</dd></div>
          <div v-if="detail.returnTrackingNo || returnTrackingLog">
            <dt>回寄物流单号</dt><dd>{{ detail.returnTrackingNo || returnTrackingLog?.reason }}</dd>
          </div>
          <div v-if="detail.outboundTrackingNo">
            <dt>售后发货</dt><dd>{{ detail.outboundCarrierCode }} {{ detail.outboundTrackingNo }}</dd>
          </div>
        </dl>

        <p v-if="actionNotice" class="action-notice" role="status" aria-live="polite">{{ actionNotice }}</p>
        <p v-if="actionError" ref="actionErrorRef" class="inline-error" role="alert" tabindex="-1">{{ actionError }}</p>

        <ol v-if="workflow.length" data-testid="aftersale-timeline" class="case-timeline" aria-label="售后进度">
          <li v-for="(step, index) in workflow" :key="index" :aria-current="index === workflow.length - 1 ? 'step' : undefined">
            {{ step.label }}<small v-if="step.at"> · {{ formatDateTime(step.at) }}</small>
            <p v-if="step.reason">{{ step.reason }}</p>
          </li>
        </ol>
        <div v-if="detail.workflowStage === 'OUTBOUND_SHIPPED'" class="aftersale-action-box">
          <button type="button" class="account-cta" :disabled="acting" @click="confirmReceipt">确认收到售后商品</button>
        </div>
        <div v-else-if="detail.workflowStage === 'AWAITING_RETURN' || (detail.status === 'APPROVED' && detail.type === 'RETURN_REFUND')" class="aftersale-action-box">
          <label v-if="detail.workflowStage === 'AWAITING_RETURN'">承运商代码<input v-model="carrierCode" /></label>
          <label for="aftersale-tracking-no">
            <span>回寄物流单号</span>
            <input id="aftersale-tracking-no" ref="trackingInputRef" v-model="trackingNo" placeholder="例如 SF1234567890" />
          </label>
          <button type="button" class="account-cta" :disabled="acting" @click="submitReturn">
            {{ acting ? '提交中…' : '提交回寄物流' }}
          </button>
        </div>

        <div v-else-if="detail.status === 'APPLIED'" class="aftersale-action-box">
          <button type="button" class="account-cta ghost" :disabled="acting" @click="cancelAftersale">
            {{ acting ? '处理中…' : '撤回售后申请' }}
          </button>
        </div>

        <div v-else-if="detail.status === 'REJECTED'" class="aftersale-action-box">
          <label for="aftersale-arbitration-reason">
            <span>仲裁说明（可选）</span>
            <input id="aftersale-arbitration-reason" v-model="arbitrationReason" placeholder="说明申请平台仲裁的理由" />
          </label>
          <button type="button" class="account-cta ghost" :disabled="acting" @click="requestArbitration">
            {{ acting ? '提交中…' : '申请平台仲裁' }}
          </button>
        </div>
      </article>

      <section class="panel-block">
        <h2>处理日志</h2>
        <p v-if="!(detail.logs || []).length" class="empty-hint">暂无状态流转日志。</p>
        <div v-else class="table-scroll">
          <table class="mall-table">
            <thead>
              <tr>
                <th scope="col">原状态</th>
                <th scope="col">新状态</th>
                <th scope="col">操作方</th>
                <th scope="col">说明</th>
                <th scope="col">时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(log, idx) in detail.logs" :key="idx">
                <td>{{ log.fromStatus ? getAftersaleStatusMeta(log.fromStatus).mallLabel : '新建' }}</td>
                <td>{{ getAftersaleStatusMeta(log.toStatus).mallLabel }}</td>
                <td>{{ log.operatorType || '—' }}</td>
                <td>{{ log.reason || '—' }}</td>
                <td>{{ formatDateTime(log.createdAt) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>
  </section>
</template>
