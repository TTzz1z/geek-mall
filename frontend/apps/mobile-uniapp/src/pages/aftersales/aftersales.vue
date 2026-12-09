<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { onLoad, onShow } from '@dcloudio/uni-app'
import type { TradeOrderDetail, TradeOrderSummary } from '@geek-mall/api-types'
import { aftersaleTimeline, newUuid } from '@geek-mall/shared-utils'
import { isLoggedIn, mobileApi } from '../../api'
import { scrollFocusedIntoView } from '../../utils/keyboard'
import {
  CLOSED_AFTERSALE_STATUSES,
  computeProratedAmount,
  formatAftersaleStatus,
  formatAftersaleType,
  formatCny
} from '../../utils/status'

const rows = ref<any[]>([])
const loading = ref(true)
const error = ref('')
const statusFilter = ref<'ALL' | 'OPEN' | 'CLOSED'>('ALL')

const selectedNo = ref('')
const detail = ref<any>(null)
const detailLoading = ref(false)
const actionError = ref('')
const acting = ref(false)
const trackingNo = ref('')
const carrierCode = ref('')
const workflow = computed(() => aftersaleTimeline(detail.value ?? {}))
const receiptKeys = new Map<string, string>()
let returnAttempt: { signature: string; key: string } | undefined

async function confirmReceipt() {
  const no = detail.value?.aftersaleNo
  if (acting.value || !no || detail.value.workflowStage !== 'OUTBOUND_SHIPPED') return
  const key = receiptKeys.get(no) ?? newUuid()
  receiptKeys.set(no, key)
  acting.value = true
  actionError.value = ''
  try {
    detail.value = await mobileApi.request(`/api/v1/aftersales/${encodeURIComponent(no)}/confirm-receipt`, {
      method: 'POST', headers: { 'X-Idempotency-Key': key }
    })
    receiptKeys.delete(no)
    await load()
  } catch (reason) {
    actionError.value = reason instanceof Error ? reason.message : '确认收货失败'
  } finally {
    acting.value = false
  }
}
const arbitrationReason = ref('')
const keyboardFocused = ref(false)

const showApply = ref(false)
const eligibleOrders = ref<TradeOrderSummary[]>([])
const ordersLoading = ref(false)
const selectedOrderDetail = ref<TradeOrderDetail | null>(null)
const applyError = ref('')
const applying = ref(false)
const applyForm = reactive({
  orderNo: '',
  orderItemId: 0,
  merchantId: 0,
  title: '',
  maxQty: 1,
  maxAmount: 0,
  type: 'REFUND_ONLY' as 'REFUND_ONLY' | 'RETURN_REFUND' | 'EXCHANGE' | 'REPAIR',
  quantity: 1,
  reason: '质量问题',
  amount: 0
})

const AFTERSALE_TYPES: Array<{ value: typeof applyForm.type; label: string }> = [
  { value: 'REFUND_ONLY', label: '仅退款' },
  { value: 'RETURN_REFUND', label: '退货退款' },
  { value: 'EXCHANGE', label: '换货（演示）' },
  { value: 'REPAIR', label: '维修（演示）' }
]

const filteredRows = computed(() => {
  if (statusFilter.value === 'ALL') return rows.value
  if (statusFilter.value === 'CLOSED') {
    return rows.value.filter(r => CLOSED_AFTERSALE_STATUSES.has(String(r.status)))
  }
  return rows.value.filter(r => !CLOSED_AFTERSALE_STATUSES.has(String(r.status)))
})

const isMonetaryType = computed(() => applyForm.type === 'REFUND_ONLY' || applyForm.type === 'RETURN_REFUND')
const detailClosed = computed(() => Boolean(detail.value && CLOSED_AFTERSALE_STATUSES.has(String(detail.value.status))))

watch(
  () => applyForm.quantity,
  (qty) => {
    if (!applyForm.orderItemId) return
    const clamped = Math.min(Math.max(1, Math.floor(Number(qty) || 1)), applyForm.maxQty)
    if (clamped !== qty && Number.isFinite(Number(qty))) {
      applyForm.quantity = clamped
    }
    applyForm.amount = computeProratedAmount(clamped, applyForm.maxQty, applyForm.maxAmount)
  }
)

async function load() {
  loading.value = true
  error.value = ''
  if (!isLoggedIn()) {
    rows.value = []
    loading.value = false
    return
  }
  try {
    const data = await mobileApi.request<any>('/api/v1/aftersales')
    rows.value = Array.isArray(data) ? data : (data.items ?? data.list ?? [])
  } catch (e) {
    error.value = e instanceof Error ? e.message : '售后记录加载失败'
    rows.value = []
  } finally {
    loading.value = false
  }
}

async function openDetail(aftersaleNo: string) {
  if (selectedNo.value === aftersaleNo && detail.value) {
    selectedNo.value = ''
    detail.value = null
    return
  }
  selectedNo.value = aftersaleNo
  detailLoading.value = true
  actionError.value = ''
  try {
    detail.value = await mobileApi.request<any>(`/api/v1/aftersales/${encodeURIComponent(aftersaleNo)}`)
  } catch (e) {
    detail.value = null
    actionError.value = e instanceof Error ? e.message : '售后详情加载失败'
  } finally {
    detailLoading.value = false
  }
}

async function cancelAftersale() {
  if (!detail.value?.aftersaleNo || acting.value) return
  acting.value = true
  actionError.value = ''
  try {
    await mobileApi.request(`/api/v1/aftersales/${encodeURIComponent(detail.value.aftersaleNo)}/cancel`, {
      method: 'POST'
    })
    uni.showToast({ title: '已取消售后', icon: 'success' })
    await load()
    detail.value = await mobileApi.request<any>(`/api/v1/aftersales/${encodeURIComponent(detail.value.aftersaleNo)}`)
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '取消失败'
  } finally {
    acting.value = false
  }
}

async function submitReturnLogistics() {
  const no = trackingNo.value.trim()
  if (!no) {
    actionError.value = '请填写回寄物流单号'
    return
  }
  if (!detail.value?.aftersaleNo || acting.value) return
  acting.value = true
  actionError.value = ''
  try {
    const caseNo = detail.value.aftersaleNo
    const carrier = carrierCode.value.trim()
    const hasWorkflow = detail.value.workflowStage === 'AWAITING_RETURN'
    if (hasWorkflow && !carrier) throw new Error('请填写承运商代码')
    const signature = JSON.stringify([caseNo, carrier, no])
    if (hasWorkflow && returnAttempt?.signature !== signature) returnAttempt = { signature, key: newUuid() }
    const carrierQuery = hasWorkflow ? `&carrierCode=${encodeURIComponent(carrier)}` : ''
    await mobileApi.request(
      `/api/v1/aftersales/${encodeURIComponent(caseNo)}/return-logistics?trackingNo=${encodeURIComponent(no)}${carrierQuery}`,
      { method: 'POST', headers: hasWorkflow && returnAttempt ? { 'X-Idempotency-Key': returnAttempt.key } : undefined }
    )
    returnAttempt = undefined
    trackingNo.value = ''
    uni.showToast({ title: '回寄单号已提交', icon: 'success' })
    await load()
    detail.value = await mobileApi.request<any>(`/api/v1/aftersales/${encodeURIComponent(detail.value.aftersaleNo)}`)
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '提交回寄单号失败'
  } finally {
    acting.value = false
  }
}

async function requestArbitration() {
  if (!detail.value?.aftersaleNo || acting.value) return
  acting.value = true
  actionError.value = ''
  const reason = arbitrationReason.value.trim() || '申请平台介入复核'
  try {
    await mobileApi.request(
      `/api/v1/aftersales/${encodeURIComponent(detail.value.aftersaleNo)}/arbitration?reason=${encodeURIComponent(reason)}`,
      { method: 'POST' }
    )
    arbitrationReason.value = ''
    uni.showToast({ title: '已发起平台仲裁', icon: 'success' })
    await load()
    detail.value = await mobileApi.request<any>(`/api/v1/aftersales/${encodeURIComponent(detail.value.aftersaleNo)}`)
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '发起仲裁失败'
  } finally {
    acting.value = false
  }
}

async function openApplyPanel() {
  showApply.value = true
  applyError.value = ''
  if (applyForm.orderItemId > 0) return
  ordersLoading.value = true
  try {
    const data = await mobileApi.request<{ items?: TradeOrderSummary[] } | TradeOrderSummary[]>('/api/v1/trade/orders')
    const all = Array.isArray(data) ? data : (data.items ?? [])
    eligibleOrders.value = all.filter(o => ['PAID', 'PARTIAL_SHIPPED', 'SHIPPED', 'COMPLETED'].includes(o.status))
    if (eligibleOrders.value.length && !applyForm.orderNo) {
      await selectOrderForApply(eligibleOrders.value[0].orderNo)
    }
  } catch (e) {
    applyError.value = e instanceof Error ? e.message : '可售后订单加载失败'
  } finally {
    ordersLoading.value = false
  }
}

async function selectOrderForApply(orderNo: string) {
  applyForm.orderNo = orderNo
  applyForm.orderItemId = 0
  selectedOrderDetail.value = null
  applyError.value = ''
  try {
    selectedOrderDetail.value = await mobileApi.request<TradeOrderDetail>(
      `/api/v1/trade/orders/${encodeURIComponent(orderNo)}`
    )
  } catch (e) {
    applyError.value = e instanceof Error ? e.message : '订单明细加载失败'
  }
}

function pickOrderItem(sub: Record<string, any>, item: Record<string, any>) {
  const maxQty = Math.max(0, Number(item.remainingRefundableQty ?? item.quantity ?? 1))
  const maxAmount = Math.max(0, Number(item.remainingRefundableAmount ?? item.payableAmount ?? 0))
  applyForm.orderItemId = Number(item.id)
  applyForm.merchantId = Number(sub.merchantId)
  applyForm.title = String(item.title || `SKU ${item.skuId}`)
  applyForm.maxQty = Math.max(1, maxQty)
  applyForm.maxAmount = maxAmount
  applyForm.quantity = Math.max(1, maxQty)
  applyForm.amount = computeProratedAmount(applyForm.quantity, applyForm.maxQty, maxAmount)
}

async function submitApply() {
  if (applying.value || !applyForm.orderNo || !applyForm.orderItemId) return
  applyError.value = ''
  if (isMonetaryType.value && (applyForm.amount <= 0 || applyForm.amount > applyForm.maxAmount)) {
    applyError.value = `申请退款金额需大于 0 且不超过 ${formatCny(applyForm.maxAmount)}`
    return
  }
  applying.value = true
  try {
    const created = await mobileApi.request<{ aftersaleNo: string }>('/api/v1/aftersales', {
      method: 'POST',
      body: {
        orderNo: applyForm.orderNo,
        orderItemId: applyForm.orderItemId,
        merchantId: applyForm.merchantId,
        type: applyForm.type,
        quantity: applyForm.quantity,
        reason: applyForm.reason.trim() || '质量问题',
        amount: isMonetaryType.value ? applyForm.amount : 0
      }
    })
    showApply.value = false
    applyForm.orderItemId = 0
    uni.showToast({ title: '售后申请已提交', icon: 'success' })
    await load()
    if (created?.aftersaleNo) {
      await openDetail(created.aftersaleNo)
    }
  } catch (e) {
    applyError.value = e instanceof Error ? e.message : '提交售后失败'
  } finally {
    applying.value = false
  }
}

function onInputFocus(e: unknown) {
  keyboardFocused.value = true
  scrollFocusedIntoView(e)
}

function onInputBlur() {
  keyboardFocused.value = false
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

function goOrders() {
  uni.navigateTo({ url: '/pages/orders/orders' })
}

onLoad((q) => {
  if (q?.apply === '1' && q?.orderNo && q?.orderItemId) {
    showApply.value = true
    applyForm.orderNo = String(q.orderNo)
    applyForm.orderItemId = Number(q.orderItemId)
    applyForm.merchantId = Number(q.merchantId || 0)
    applyForm.title = decodeURIComponent(String(q.title || '售后商品'))
    applyForm.maxQty = Math.max(1, Number(q.maxQty || 1))
    applyForm.maxAmount = Math.max(0, Number(q.maxAmount || 0))
    applyForm.quantity = applyForm.maxQty
    applyForm.amount = computeProratedAmount(applyForm.quantity, applyForm.maxQty, applyForm.maxAmount)
  }
})

onShow(load)
</script>

<template>
  <view class="page aftersales-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>登录后查询或申请售后服务</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <template v-else>
      <view class="top-actions card">
        <view class="top-head">
          <view>
            <text class="h">售后服务</text>
            <text class="muted">支持退货退款、仅退款查询与申请（演示流程）</text>
          </view>
          <view class="apply-toggle" @click="showApply ? (showApply = false) : openApplyPanel()">
            {{ showApply ? '返回列表' : '+ 申请售后' }}
          </view>
        </view>
        <view class="filter-row">
          <text
            v-for="tab in [
              { k: 'ALL', l: '全部' },
              { k: 'OPEN', l: '处理中' },
              { k: 'CLOSED', l: '已关闭' }
            ]"
            :key="tab.k"
            class="filter-chip"
            :class="{ active: statusFilter === tab.k }"
            @click="statusFilter = tab.k as any"
          >{{ tab.l }}</text>
        </view>
      </view>

      <view v-if="showApply" class="card apply-card">
        <text class="h">发起售后申请</text>
        <text v-if="ordersLoading" class="muted">加载已支付订单中…</text>
        <template v-else>
          <view v-if="!applyForm.orderItemId" class="order-pick-section">
            <text class="muted" style="display:block;margin-top:8rpx">请选择需要申请售后的订单与商品：</text>
            <view v-if="!eligibleOrders.length" class="state-box" style="margin-top:16rpx">
              <text class="muted">暂无已支付订单可发起售后</text>
              <view class="retry-btn" @click="goOrders">查看我的订单</view>
            </view>
            <view v-else class="order-chip-list">
              <text
                v-for="o in eligibleOrders"
                :key="o.orderNo"
                class="order-chip"
                :class="{ active: applyForm.orderNo === o.orderNo }"
                @click="selectOrderForApply(o.orderNo)"
              >{{ o.orderNo }}</text>
            </view>
            <view v-if="selectedOrderDetail" class="pick-items">
              <view v-for="sub in selectedOrderDetail.subOrders" :key="sub.subOrderNo">
                <view
                  v-for="item in sub.items"
                  :key="item.id"
                  class="pick-item-row"
                  @click="pickOrderItem(sub, item)"
                >
                  <view style="flex:1;min-width:0">
                    <text class="item-title">{{ item.title }}</text>
                    <text class="muted">× {{ item.quantity }} · {{ formatCny(item.payableAmount) }}</text>
                  </view>
                  <text class="link">选择</text>
                </view>
              </view>
            </view>
          </view>

          <view v-else class="apply-form">
            <text class="muted">订单：{{ applyForm.orderNo }}</text>
            <text class="item-title" style="display:block;margin-top:6rpx">{{ applyForm.title }}</text>

            <text class="field-label">售后类型</text>
            <view class="type-row">
              <text
                v-for="t in AFTERSALE_TYPES"
                :key="t.value"
                class="type-chip"
                :class="{ active: applyForm.type === t.value }"
                @click="applyForm.type = t.value"
              >{{ t.label }}</text>
            </view>

            <view class="qty-row">
              <text class="field-label">售后数量（最多 {{ applyForm.maxQty }} 件）</text>
              <view class="qty-controls">
                <view class="qty-btn" @click="applyForm.quantity = Math.max(1, applyForm.quantity - 1)">-</view>
                <text class="qty-val">{{ applyForm.quantity }}</text>
                <view class="qty-btn" @click="applyForm.quantity = Math.min(applyForm.maxQty, applyForm.quantity + 1)">+</view>
              </view>
            </view>

            <view v-if="isMonetaryType" class="field-group">
              <text class="field-label">申请退款金额（上限 {{ formatCny(applyForm.maxAmount) }}）</text>
              <input
                v-model.number="applyForm.amount"
                type="digit"
                class="input"
                @focus="onInputFocus"
                @blur="onInputBlur"
              />
            </view>

            <view class="field-group">
              <text class="field-label">申请原因</text>
              <input
                v-model="applyForm.reason"
                class="input"
                placeholder="例如：外观磕碰 / 配件缺失 / 质量问题"
                @focus="onInputFocus"
                @blur="onInputBlur"
              />
            </view>

            <text v-if="applyError" class="warn" style="display:block;margin-top:12rpx">{{ applyError }}</text>
            <view class="btn-row">
              <view class="btn-outline" @click="applyForm.orderItemId = 0">重选商品</view>
              <view class="btn-primary brand btn-flex" :class="{ disabled: applying }" @click="submitApply">
                {{ applying ? '提交中…' : '提交售后申请' }}
              </view>
            </view>
          </view>
        </template>
      </view>

      <view v-if="loading" class="empty">加载售后记录中…</view>
      <view v-else-if="error" class="empty state-box">
        <text class="warn">{{ error }}</text>
        <view class="retry-btn" @click="load">重试加载</view>
      </view>
      <view v-else-if="!filteredRows.length" class="empty state-box">
        <text>暂无符合条件的售后单</text>
        <view class="btn-primary brand cta-inline" @click="openApplyPanel">发起售后申请</view>
      </view>
      <view v-else v-for="row in filteredRows" :key="row.aftersaleNo || row.id" class="card">
        <view class="row-head" @click="openDetail(row.aftersaleNo)">
          <text class="h no">{{ row.aftersaleNo || row.id }}</text>
          <text class="status-pill" :class="{ closed: CLOSED_AFTERSALE_STATUSES.has(row.status) }">
            {{ formatAftersaleStatus(row.status) }}
          </text>
        </view>
        <text class="muted meta-line">
          {{ formatAftersaleType(row.type) }} · 订单 {{ row.orderNo || '—' }}
        </text>
        <view class="amount-row">
          <text class="muted">申请 {{ formatCny(row.requestedAmount) }}</text>
          <text class="link" @click="openDetail(row.aftersaleNo)">
            {{ selectedNo === row.aftersaleNo ? '收起详情 ▲' : '详情与操作 ▼' }}
          </text>
        </view>

        <view v-if="selectedNo === row.aftersaleNo" class="detail-box">
          <text v-if="detailLoading" class="muted">正在加载售后详情…</text>
          <template v-else-if="detail">
            <text class="muted meta-line">申请原因：{{ detail.reason || '—' }}</text>
            <text class="muted meta-line">
              系统试算：{{ formatCny(detail.estimatedAmount ?? detail.requestedAmount) }} · 实退：{{ formatCny(detail.actualRefundAmount ?? detail.approvedAmount) }}
            </text>
            <text v-if="detailClosed" class="muted meta-line">该售后单已进入终态，操作已关闭。</text>

            <view v-if="workflow.length" data-testid="aftersale-timeline" class="logs">
              <text class="field-label">售后进度</text>
              <text v-if="detail.outboundTrackingNo" class="meta-line muted">{{ detail.outboundCarrierCode }} {{ detail.outboundTrackingNo }}</text>
              <view v-for="(step, index) in workflow" :key="index" class="log-row">
                <text>{{ step.label }}</text>
                <text v-if="step.at || step.reason" class="muted">{{ step.at }} {{ step.reason }}</text>
              </view>
            </view>
            <button v-if="detail.workflowStage === 'OUTBOUND_SHIPPED'" class="btn-primary" :disabled="acting" @click="confirmReceipt">确认收到售后商品</button>
            <view v-if="detail.workflowStage === 'AWAITING_RETURN' || (detail.status === 'APPROVED' && detail.type !== 'REFUND_ONLY')" class="field-group">
              <input v-if="detail.workflowStage === 'AWAITING_RETURN'" v-model="carrierCode" class="input" placeholder="承运商代码" />
              <text class="field-label">填写回寄物流单号</text>
              <view class="inline-form">
                <input
                  v-model="trackingNo"
                  class="input inline-input"
                  placeholder="输入快递单号"
                  @focus="onInputFocus"
                  @blur="onInputBlur"
                />
                <view class="inline-submit" @click="submitReturnLogistics">提交</view>
              </view>
            </view>

            <view v-if="detail.status === 'REJECTED'" class="field-group">
              <text class="field-label">对驳回结果有异议？可申请平台仲裁</text>
              <view class="inline-form">
                <input
                  v-model="arbitrationReason"
                  class="input inline-input"
                  placeholder="补充仲裁说明"
                  @focus="onInputFocus"
                  @blur="onInputBlur"
                />
                <view class="inline-submit" @click="requestArbitration">申请仲裁</view>
              </view>
            </view>

            <view v-if="detail.status === 'APPLIED' || detail.status === 'APPROVED'" class="btn-outline" style="margin-top:16rpx" @click="cancelAftersale">
              {{ acting ? '处理中…' : '撤销售后申请' }}
            </view>

            <text v-if="actionError" class="warn" style="display:block;margin-top:12rpx">{{ actionError }}</text>

            <view v-if="detail.logs?.length" class="logs">
              <text class="field-label">流转记录</text>
              <view v-for="(log, idx) in detail.logs" :key="idx" class="log-row">
                <text class="muted">{{ formatAftersaleStatus(log.toStatus) }} · {{ log.createdAt }}</text>
                <text v-if="log.reason" class="muted">{{ log.reason }}</text>
              </view>
            </view>
          </template>
        </view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.aftersales-page { overflow-x: hidden; }
.h { font-size: 30rpx; font-weight: 750; }
.no { word-break: break-all; flex: 1; min-width: 0; }
.top-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12rpx; }
.apply-toggle {
  padding: 10rpx 22rpx; border-radius: 999rpx; background: #ff6a2b; color: #fff; font-size: 24rpx; font-weight: 700; flex-shrink: 0;
}
.filter-row { display: flex; gap: 12rpx; margin-top: 16rpx; }
.filter-chip {
  padding: 8rpx 22rpx; border-radius: 999rpx; background: #f3f5f7; color: #4b5563; font-size: 24rpx; font-weight: 600;
}
.filter-chip.active { background: #17191c; color: #fff; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.cta-inline { min-width: 220rpx; padding: 0 36rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.row-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12rpx; }
.status-pill {
  padding: 6rpx 14rpx; border-radius: 999rpx; background: #fff3ec; color: #ff6a2b; font-size: 22rpx; font-weight: 600; flex-shrink: 0;
}
.status-pill.closed { background: #f3f5f7; color: #6b7280; }
.meta-line { display: block; margin-top: 8rpx; line-height: 1.45; }
.amount-row { display: flex; justify-content: space-between; align-items: center; margin-top: 12rpx; }
.link { font-size: 24rpx; color: #ff6a2b; font-weight: 600; }
.detail-box { margin-top: 16rpx; padding-top: 14rpx; border-top: 1rpx solid #eef1f3; }
.field-group { margin-top: 16rpx; }
.field-label { display: block; font-size: 24rpx; font-weight: 600; color: #374151; margin-top: 14rpx; }
.input {
  margin-top: 8rpx; min-height: 76rpx; padding: 0 20rpx; background: #f3f5f7; border-radius: 12rpx; font-size: 26rpx;
}
.inline-form { display: flex; align-items: center; gap: 12rpx; margin-top: 8rpx; }
.inline-input { flex: 1; margin-top: 0; min-width: 0; }
.inline-submit {
  padding: 18rpx 26rpx; border-radius: 12rpx; background: #17191c; color: #fff; font-size: 24rpx; font-weight: 600; flex-shrink: 0;
}
.type-row { display: flex; flex-wrap: wrap; gap: 10rpx; margin-top: 10rpx; }
.type-chip {
  padding: 10rpx 20rpx; border-radius: 10rpx; background: #f3f5f7; color: #4b5563; font-size: 24rpx;
}
.type-chip.active { background: #fff3ec; color: #ff6a2b; border: 2rpx solid #ff6a2b; font-weight: 600; }
.qty-row { display: flex; align-items: center; justify-content: space-between; margin-top: 16rpx; }
.qty-controls { display: flex; align-items: center; gap: 14rpx; }
.qty-btn {
  width: 52rpx; height: 52rpx; border-radius: 10rpx; background: #f0f2f4;
  display: flex; align-items: center; justify-content: center; font-weight: 700;
}
.qty-val { min-width: 40rpx; text-align: center; font-weight: 700; }
.btn-row { display: flex; gap: 14rpx; margin-top: 20rpx; }
.btn-outline {
  min-height: 76rpx; padding: 0 24rpx; border-radius: 999rpx; border: 2rpx solid #d0d5dd;
  display: flex; align-items: center; justify-content: center; font-size: 26rpx; font-weight: 600;
}
.btn-flex { flex: 1; margin-top: 0 !important; min-height: 76rpx; }
.order-chip-list { display: flex; flex-wrap: wrap; gap: 10rpx; margin-top: 12rpx; }
.order-chip {
  padding: 10rpx 18rpx; border-radius: 10rpx; background: #f3f5f7; font-size: 22rpx;
}
.order-chip.active { background: #17191c; color: #fff; }
.pick-items { margin-top: 14rpx; display: flex; flex-direction: column; gap: 10rpx; }
.pick-item-row {
  display: flex; align-items: center; justify-content: space-between; gap: 12rpx;
  padding: 16rpx; border-radius: 12rpx; background: #f8fafc;
}
.item-title { font-size: 26rpx; font-weight: 600; display: block; word-break: break-word; }
.logs { margin-top: 16rpx; padding-top: 12rpx; border-top: 1rpx solid #eef1f3; }
.log-row { display: flex; flex-direction: column; gap: 4rpx; padding: 8rpx 0; }
</style>
