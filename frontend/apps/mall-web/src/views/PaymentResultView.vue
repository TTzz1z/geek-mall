<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, RouterLink } from 'vue-router'
import { PhCheckCircle as Check, PhWarningCircle as Warning } from '@phosphor-icons/vue'
import type { PaymentInfo } from '@geek-mall/api-types'
import { tradeApi } from '../api/trade'
import { formatPrice } from '../utils/trade-helpers'

const route = useRoute()
const payment = ref<PaymentInfo | null>(null)
const loading = ref(true)
const error = ref('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    payment.value = await tradeApi.payment(String(route.query.paymentNo))
  } catch (e) {
    error.value = e instanceof Error ? e.message : '支付结果加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="trade-page result-page">
    <div v-if="loading" class="trade-state" aria-live="polite">正在确认支付结果…</div>
    <div v-else-if="error" class="trade-state error" role="alert">
      <p>{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试</button>
        <RouterLink class="account-cta" to="/user/orders">返回订单</RouterLink>
      </div>
    </div>
    <article v-else-if="payment" aria-live="polite">
      <Check v-if="payment.status === 'SUCCESS'" :size="58" aria-hidden="true" />
      <Warning v-else :size="58" aria-hidden="true" />
      <p>PAYMENT RESULT</p>
      <h1>{{ payment.status === 'SUCCESS' ? '支付成功' : '支付处理中' }}</h1>
      <strong>{{ formatPrice(payment.amount) }}</strong>
      <span>支付单 {{ payment.paymentNo }}</span>
      <div>
        <RouterLink :to="`/user/orders/${payment.orderNo}`">查看订单</RouterLink>
        <RouterLink to="/search">继续购物</RouterLink>
      </div>
    </article>
  </section>
</template>
