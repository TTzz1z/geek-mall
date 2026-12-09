<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { TradeOrderDetail } from '@geek-mall/api-types'
import { getOrderStatusMeta } from '@geek-mall/business-enums'
import { renderStatusBadgeSymbol } from '@geek-mall/shared-icons'
import { formatCny } from '@geek-mall/shared-utils'
import { tradeApi } from '../api/trade'
import { aftersaleApi } from '../api/phase4'
import { focusActionable, formatPrice } from '../utils/trade-helpers'

const route = useRoute()
const router = useRouter()
const order = ref<TradeOrderDetail | null>(null)
const orderAftersales = ref<any[]>([])
const loading = ref(true)
const error = ref('')
const cancelError = ref('')
const applyError = ref('')
const applying = ref(false)
const cancelErrorRef = ref<HTMLElement | null>(null)
const applyErrorRef = ref<HTMLElement | null>(null)
const aftersaleTypeRef = ref<HTMLSelectElement | null>(null)
const aftersaleAmountRef = ref<HTMLInputElement | null>(null)
const aftersaleReasonRef = ref<HTMLInputElement | null>(null)
const applyForm = ref({
  orderItemId: 0,
  merchantId: 0,
  title: '',
  maxQty: 1,
  maxAmount: 0,
  type: 'REFUND_ONLY',
  quantity: 1,
  reason: '质量问题',
  amount: 0
})

function roundCents(v: number) {
  return Math.round((Number(v) || 0) * 100) / 100
}

function computeProratedAmount(qty: number, remainingQty: number, remainingAmount: number) {
  if (remainingQty <= 0 || remainingAmount <= 0) return 0
  const safeQty = Math.min(Math.max(1, Math.floor(qty || 1)), remainingQty)
  if (safeQty >= remainingQty) {
    return roundCents(remainingAmount)
  }
  const remainingCents = Math.round(remainingAmount * 100)
  return Math.floor((remainingCents * safeQty) / remainingQty) / 100
}

function getItemRefundStats(item: any) {
  const purchasedQty = Math.max(0, Number(item.quantity) || 0)
  const payable = Math.max(0, Number(item.payableAmount) || 0)
  const related = orderAftersales.value.filter(
    a => Number(a.orderItemId) === Number(item.id) && !['CANCELLED', 'REJECTED'].includes(String(a.status))
  )
  const openAftersale = related.find(a => !['COMPLETED'].includes(String(a.status))) ?? null

  const hasBackendStats =
    item.remainingRefundableQty !== undefined &&
    item.remainingRefundableQty !== null &&
    item.remainingRefundableAmount !== undefined &&
    item.remainingRefundableAmount !== null

  if (hasBackendStats) {
    return {
      remainingQty: Math.max(0, Number(item.remainingRefundableQty)),
      remainingAmount: Math.max(0, roundCents(Number(item.remainingRefundableAmount))),
      openAftersale
    }
  }

  const usedQty = related.reduce((sum, a) => sum + (Number(a.quantity) || 0), 0)
  const usedAmount = related.reduce(
    (sum, a) => sum + (Number(a.actualRefundAmount ?? a.approvedAmount ?? a.requestedAmount ?? 0) || 0),
    0
  )
  return {
    remainingQty: Math.max(0, purchasedQty - usedQty),
    remainingAmount: Math.max(0, roundCents(payable - usedAmount)),
    openAftersale
  }
}

const isMonetaryType = computed(() =>
  applyForm.value.type === 'REFUND_ONLY' || applyForm.value.type === 'RETURN_REFUND'
)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const orderNo = String(route.params.orderNo)
    const [orderData, allAftersales] = await Promise.all([
      tradeApi.order(orderNo),
      aftersaleApi.list().catch(() => [])
    ])
    order.value = orderData
    orderAftersales.value = (Array.isArray(allAftersales) ? allAftersales : []).filter(
      (a: any) => a.orderNo === orderNo
    )
  } catch (e) {
    error.value = e instanceof Error ? e.message : '订单加载失败'
  } finally {
    loading.value = false
  }
}

async function cancel() {
  if (!order.value || !confirm('确认取消该订单并释放库存与优惠？')) return
  cancelError.value = ''
  try {
    order.value = await tradeApi.cancel(order.value.orderNo)
  } catch (e) {
    cancelError.value = e instanceof Error ? e.message : '取消订单失败'
    await focusActionable(() => cancelErrorRef.value)
  }
}

async function prepareApply(item: any, sub: any) {
  const stats = getItemRefundStats(item)
  if (stats.remainingQty <= 0 || stats.openAftersale) return
  applyError.value = ''
  const defaultQty = stats.remainingQty
  applyForm.value = {
    orderItemId: item.id,
    merchantId: sub.merchantId,
    title: item.title || `SKU ${item.skuId}`,
    maxQty: stats.remainingQty,
    maxAmount: stats.remainingAmount,
    type: 'REFUND_ONLY',
    quantity: defaultQty,
    reason: '质量问题',
    amount: computeProratedAmount(defaultQty, stats.remainingQty, stats.remainingAmount)
  }
  await focusActionable(() => aftersaleTypeRef.value)
}

watch(
  () => applyForm.value.quantity,
  (newQty) => {
    if (!applyForm.value.orderItemId) return
    const clamped = Math.min(Math.max(1, Math.floor(Number(newQty) || 1)), applyForm.value.maxQty)
    if (clamped !== newQty && Number.isFinite(Number(newQty))) {
      applyForm.value.quantity = clamped
    }
    applyForm.value.amount = computeProratedAmount(
      clamped,
      applyForm.value.maxQty,
      applyForm.value.maxAmount
    )
  }
)

async function submitAftersale() {
  if (!order.value || !applyForm.value.orderItemId || applying.value) return
  applyError.value = ''
  const qty = Math.min(Math.max(1, Math.floor(Number(applyForm.value.quantity) || 1)), applyForm.value.maxQty)
  const amount = roundCents(Number(applyForm.value.amount) || 0)
  if (isMonetaryType.value && (amount <= 0 || amount > applyForm.value.maxAmount)) {
    applyError.value = `申请金额需大于 0 且不超过剩余可退金额 ¥${applyForm.value.maxAmount.toFixed(2)}`
    await focusActionable(() => aftersaleAmountRef.value, () => applyErrorRef.value)
    return
  }
  if (!applyForm.value.reason.trim()) {
    applyError.value = '请填写售后申请原因'
    await focusActionable(() => aftersaleReasonRef.value, () => applyErrorRef.value)
    return
  }
  applying.value = true
  let failed = false
  try {
    const result = await aftersaleApi.apply({
      orderNo: order.value.orderNo,
      orderItemId: applyForm.value.orderItemId,
      merchantId: applyForm.value.merchantId,
      type: applyForm.value.type,
      quantity: qty,
      reason: applyForm.value.reason.trim(),
      amount: isMonetaryType.value ? amount : 0
    })
    await router.push(`/user/aftersales/${result.aftersaleNo}`)
  } catch (e) {
    failed = true
    applyError.value = e instanceof Error ? e.message : '售后申请失败'
  } finally {
    applying.value = false
  }
  if (failed) {
    await focusActionable(() => applyErrorRef.value)
  }
}

onMounted(load)
</script>

<template>
  <section class="trade-page order-detail-page">
    <div v-if="loading" class="trade-state" aria-live="polite">正在载入订单详情…</div>
    <div v-else-if="error" class="trade-state error" role="alert">
      <p>{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/user/orders">返回订单</RouterLink>
      </div>
    </div>
    <template v-else-if="order">
      <header class="order-detail-head">
        <p>ORDER {{ order.orderNo }}</p>
        <h1>
          <span aria-hidden="true">{{ renderStatusBadgeSymbol(getOrderStatusMeta(order.status).tone) }}</span>
          {{ getOrderStatusMeta(order.status).label }}
        </h1>
        <span>库存状态 {{ order.inventoryStatus }} · 应付 {{ formatPrice(order.payableAmount) }}</span>
        <div>
          <button v-if="order.status==='PENDING_PAYMENT'" type="button" @click="router.push(`/cashier/${order.orderNo}`)">继续支付</button>
          <button v-if="order.status==='PENDING_PAYMENT'" type="button" class="secondary" @click="cancel">取消订单</button>
          <RouterLink class="secondary-link" to="/user/orders">返回订单</RouterLink>
          <RouterLink class="secondary-link" to="/search">继续购物</RouterLink>
        </div>
        <p v-if="cancelError" ref="cancelErrorRef" class="inline-error" role="alert" tabindex="-1">{{ cancelError }}</p>
      </header>
      <article class="order-address">
        <h2>收货信息</h2>
        <p>{{ order.address.receiver }} · {{ order.address.mobile }}</p>
        <span>{{ order.address.regionCode }} {{ order.address.detail }}</span>
      </article>
      <article v-for="sub in order.subOrders" :key="sub.subOrderNo" class="order-sub">
        <header>
          <div>
            <small>子订单 {{ sub.subOrderNo }}</small>
            <h2>{{ sub.shopName }}</h2>
          </div>
          <strong>{{ getOrderStatusMeta(sub.status).label }}</strong>
        </header>
        <div v-for="item in sub.items" :key="item.id" class="order-item">
          <img :src="item.coverUrl" :alt="item.title" />
          <div>
            <b>{{ item.title }}</b>
            <small>SKU {{ item.skuId }} · × {{ item.quantity }}</small>
            <small v-if="order.status==='PAID' || order.status==='COMPLETED'" class="refundable-hint">
              剩余可退 {{ getItemRefundStats(item).remainingQty }} 件 · {{ formatCny(getItemRefundStats(item).remainingAmount) }}
              <template v-if="getItemRefundStats(item).openAftersale">
                （进行中售后：{{ getItemRefundStats(item).openAftersale.aftersaleNo }}）
              </template>
            </small>
            <button
              v-if="order.status==='PAID' || order.status==='COMPLETED'"
              type="button"
              class="secondary"
              :disabled="getItemRefundStats(item).remainingQty <= 0 || Boolean(getItemRefundStats(item).openAftersale)"
              @click="prepareApply(item, sub)"
            >
              {{ getItemRefundStats(item).openAftersale ? '售后处理中' : getItemRefundStats(item).remainingQty <= 0 ? '已全额售后' : '申请售后' }}
            </button>
          </div>
          <span>{{ formatPrice(item.payableAmount) }}</span>
        </div>
        <footer>
          <span v-for="plan in sub.fulfillmentPlans" :key="`${plan.warehouseId}-${plan.skuId}`">仓 {{ plan.warehouseId }} · SKU {{ plan.skuId }} × {{ plan.quantity }}</span>
        </footer>
      </article>

      <aside v-if="applyForm.orderItemId" class="order-aftersale-panel">
        <h2>售后申请 · {{ applyForm.title }}</h2>
        <p class="panel-tip">
          演示环境说明：售后审核、仓库收货、换货、维修及退款到账均为模拟演示流程，不发生真实银行渠道资金划转。
        </p>
        <p class="refundable-summary">
          本商品行当前剩余可退 {{ applyForm.maxQty }} 件，剩余可退金额 {{ formatCny(applyForm.maxAmount) }}。
        </p>
        <div class="user-form wide">
          <label for="aftersale-type">
            售后类型
            <select id="aftersale-type" ref="aftersaleTypeRef" v-model="applyForm.type">
              <option value="REFUND_ONLY">仅退款</option>
              <option value="RETURN_REFUND">退货退款</option>
              <option value="EXCHANGE">换货（模拟演示）</option>
              <option value="REPAIR">维修（模拟演示）</option>
            </select>
          </label>
          <label for="aftersale-qty">
            申请数量（最多 {{ applyForm.maxQty }} 件）
            <input id="aftersale-qty" v-model.number="applyForm.quantity" type="number" min="1" :max="applyForm.maxQty" />
          </label>
          <label for="aftersale-reason">
            申请原因
            <input id="aftersale-reason" ref="aftersaleReasonRef" v-model="applyForm.reason" placeholder="请填写售后原因" />
          </label>
          <label v-if="isMonetaryType" for="aftersale-amount">
            预估退款金额（随数量按比例试算，尾差由末件承接）
            <input id="aftersale-amount" ref="aftersaleAmountRef" v-model.number="applyForm.amount" type="number" min="0.01" :max="applyForm.maxAmount" step="0.01" />
          </label>
        </div>
        <p v-if="applyError" ref="applyErrorRef" class="inline-error" role="alert" tabindex="-1">{{ applyError }}</p>
        <div class="address-form-actions">
          <button type="button" class="account-cta ghost" @click="applyForm.orderItemId = 0">取消</button>
          <button :disabled="applying" type="button" class="account-cta" @click="submitAftersale">
            {{ applying ? '提交中…' : '提交售后' }}
          </button>
        </div>
      </aside>

      <aside class="order-total">
        <span>商品金额 {{ formatPrice(order.totalAmount) }}</span>
        <span>优惠 −{{ formatPrice(order.discountAmount) }}</span>
        <strong>实付 {{ formatPrice(order.paidAmount || order.payableAmount) }}</strong>
      </aside>
    </template>
  </section>
</template>
