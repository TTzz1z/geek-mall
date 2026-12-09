<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CheckoutPayload } from '@geek-mall/api-types'
import { addressApi, marketingApi, type UserAddress } from '../api/phase4'
import { tradeApi, type CheckoutPreviewRequest } from '../api/trade'
import { authPath, isLoggedIn } from '../auth'
import { PROMOTION_DISCLOSURES, focusActionable, formatPrice } from '../utils/trade-helpers'

const route = useRoute()
const router = useRouter()
const preview = ref<CheckoutPayload | null>(null)
const addressLoading = ref(false)
const addressError = ref('')
const requoting = ref(false)
const submitting = ref(false)
const quoteError = ref('')
const pointsError = ref('')
const submitError = ref('')
const needAuth = ref(!isLoggedIn())
const idempotencyKey = ref(newKey())
const addresses = ref<UserAddress[]>([])
const coupons = ref<any[]>([])
const selectedAddressId = ref<number | null>(null)
const selectedCouponId = ref<number | null>(null)
const pointsToUse = ref(0)
let quoteSeq = 0

const addressSelectRef = ref<HTMLSelectElement | null>(null)
const addressRetryRef = ref<HTMLButtonElement | null>(null)
const addAddressLinkRef = ref<{ $el?: HTMLElement } | null>(null)
const couponSelectRef = ref<HTMLSelectElement | null>(null)
const pointsInputRef = ref<HTMLInputElement | null>(null)
const quoteErrorRef = ref<HTMLElement | null>(null)
const quoteRetryRef = ref<HTMLButtonElement | null>(null)
const submitErrorRef = ref<HTMLElement | null>(null)

function newKey() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `ck-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

const isBuyNow = computed(() => route.query.mode === 'buyNow' && Number(route.query.skuId) > 0)
const directSkuId = computed(() => Math.max(0, Number(route.query.skuId) || 0))
const directQuantity = computed(() => Math.max(1, Math.floor(Number(route.query.quantity) || 1)))
const itemIds = computed(() => String(route.query.items ?? '').split(',').map(Number).filter(n => n > 0))
const selectedAddress = computed(() => addresses.value.find(a => a.id === selectedAddressId.value) ?? null)
const canSubmit = computed(() =>
  !addressLoading.value &&
  !addressError.value &&
  !requoting.value &&
  !submitting.value &&
  !quoteError.value &&
  !pointsError.value &&
  Boolean(selectedAddressId.value) &&
  Boolean(preview.value?.checkoutToken)
)

function couponOptionLabel(c: any) {
  const minThreshold = Number(c.minAmount ?? c.thresholdAmount ?? c.minSpend ?? 0)
  const cond = minThreshold > 0 ? `（满 ¥${minThreshold} 可用）` : '（无门槛）'
  return `${c.name} -¥${c.discountAmount}${cond}`
}

function invalidateQuote(rotateIntentKey = false) {
  preview.value = null
  quoteError.value = ''
  pointsError.value = ''
  submitError.value = ''
  if (rotateIntentKey) {
    idempotencyKey.value = newKey()
  }
}

async function loadAddresses() {
  if (!isLoggedIn()) {
    needAuth.value = true
    return
  }
  needAuth.value = false
  addressLoading.value = true
  addressError.value = ''
  try {
    addresses.value = await addressApi.list()
    const def = addresses.value.find(a => a.isDefault) || addresses.value[0]
    selectedAddressId.value = def?.id ?? null
  } catch (e) {
    addresses.value = []
    selectedAddressId.value = null
    addressError.value = e instanceof Error ? e.message : '收货地址加载失败'
  } finally {
    addressLoading.value = false
  }
  try {
    coupons.value = (await marketingApi.myCoupons()).filter((c: any) => c.status === 'UNUSED')
  } catch {
    coupons.value = []
  }
}

async function calculate(opts: { rotateKey?: boolean; focusOnError?: boolean } = {}) {
  const shouldFocus = opts.focusOnError ?? true
  invalidateQuote(Boolean(opts.rotateKey))
  if (addressError.value) {
    if (shouldFocus) await focusActionable(() => addressRetryRef.value)
    return
  }
  if (!selectedAddressId.value || !selectedAddress.value) {
    quoteError.value = '请先选择或添加收货地址'
    if (shouldFocus) await focusActionable(() => addressSelectRef.value, () => addAddressLinkRef.value, () => quoteErrorRef.value)
    return
  }
  if (!isBuyNow.value && !itemIds.value.length) {
    quoteError.value = '缺少需要结算的商品'
    if (shouldFocus) await focusActionable(() => quoteErrorRef.value)
    return
  }
  const rawPoints = Number(pointsToUse.value)
  if (!Number.isFinite(rawPoints) || rawPoints < 0 || !Number.isInteger(rawPoints)) {
    pointsError.value = '使用积分需为不小于 0 的整数'
    quoteError.value = pointsError.value
    if (shouldFocus) await focusActionable(() => pointsInputRef.value)
    return
  }
  const seq = ++quoteSeq
  requoting.value = true
  quoteError.value = ''
  let failed = false
  try {
    const addr = selectedAddress.value
    const payload: CheckoutPreviewRequest = {
      addressId: selectedAddressId.value,
      receiver: addr.receiver,
      mobile: addr.mobile,
      regionCode: addr.regionCode,
      addressDetail: addr.detail,
      deliveryMethod: 'STANDARD',
      userCouponId: selectedCouponId.value,
      pointsToUse: rawPoints > 0 ? rawPoints : null
    }
    if (isBuyNow.value) {
      payload.source = 'BUY_NOW'
      payload.directItem = { skuId: directSkuId.value, quantity: directQuantity.value }
    } else {
      payload.source = 'CART'
      payload.cartItemIds = itemIds.value
    }
    const result = await tradeApi.preview(payload)
    if (seq !== quoteSeq) return
    preview.value = result
  } catch (e) {
    if (seq !== quoteSeq) return
    failed = true
    preview.value = null
    quoteError.value = e instanceof Error ? e.message : '结算试算失败'
  } finally {
    if (seq === quoteSeq) {
      requoting.value = false
    }
  }
  if (failed && seq === quoteSeq && shouldFocus) {
    await focusActionable(() => quoteRetryRef.value, () => quoteErrorRef.value, () => couponSelectRef.value)
  }
}

function onInputChanged() {
  void calculate({ rotateKey: true, focusOnError: true })
}

async function retryAddresses() {
  await loadAddresses()
  if (!needAuth.value && addressError.value) {
    await focusActionable(() => addressRetryRef.value)
    return
  }
  if (!needAuth.value && !addressError.value && selectedAddressId.value) {
    await calculate({ rotateKey: true, focusOnError: true })
  }
}

async function submit() {
  if (!canSubmit.value || !preview.value) return
  submitting.value = true
  submitError.value = ''
  let failed = false
  try {
    const order = await tradeApi.createOrder(
      {
        checkoutToken: preview.value.checkoutToken,
        addressId: selectedAddressId.value,
        remarkByShop: {}
      },
      idempotencyKey.value
    )
    await router.push(`/cashier/${order.orderNo}`)
  } catch (e) {
    failed = true
    submitError.value = e instanceof Error ? e.message : '订单提交失败'
  } finally {
    submitting.value = false
  }
  if (failed) {
    await focusActionable(() => submitErrorRef.value)
  }
}

onMounted(async () => {
  await loadAddresses()
  if (!needAuth.value && !addressError.value && selectedAddressId.value) {
    await calculate({ focusOnError: false })
  }
})
</script>

<template>
  <section class="trade-page checkout-page">
    <header class="trade-hero compact trade-hero-split">
      <div>
        <p>{{ isBuyNow ? 'DIRECT CHECKOUT' : 'CHECKOUT' }}</p>
        <h1>确认订单</h1>
      </div>
      <div class="return-links">
        <RouterLink class="account-cta ghost" to="/cart">返回购物车</RouterLink>
        <RouterLink class="account-cta ghost" to="/search">继续购物</RouterLink>
      </div>
    </header>
    <div v-if="needAuth" class="trade-empty auth-needed">
      <h2>结算前请先注册或登录</h2>
      <p>未登录无法创建订单与支付。</p>
      <div class="auth-needed-actions">
        <RouterLink class="account-cta" :to="authPath('register', { reason: 'checkout', redirect: route.fullPath })">去注册</RouterLink>
        <RouterLink class="account-cta ghost" :to="authPath('login', { reason: 'checkout', redirect: route.fullPath })">去登录</RouterLink>
      </div>
    </div>
    <div v-else class="checkout-grid">
      <div>
        <article class="checkout-panel">
          <h2>收货地址</h2>
          <div v-if="addressLoading" class="trade-state compact-state" aria-live="polite">正在加载收货地址…</div>
          <div v-else-if="addressError" class="trade-state error compact-state" role="alert">
            <p>{{ addressError }}</p>
            <button ref="addressRetryRef" type="button" class="account-cta ghost" @click="retryAddresses">重试加载地址</button>
          </div>
          <template v-else>
            <label class="checkout-field" for="checkout-address">
              <span>选择收货人</span>
              <select id="checkout-address" ref="addressSelectRef" v-model="selectedAddressId" aria-label="选择收货地址" @change="onInputChanged">
                <option disabled :value="null">请选择地址簿地址</option>
                <option v-for="a in addresses" :key="a.id" :value="a.id">
                  {{ a.receiver }} · {{ a.mobile }} · {{ a.regionName }} {{ a.detail }}
                </option>
              </select>
            </label>
            <p v-if="selectedAddress" class="selected-address-card">
              <strong>{{ selectedAddress.receiver }}</strong>
              <span>{{ selectedAddress.mobile }}</span>
              <span>{{ selectedAddress.regionName }} {{ selectedAddress.detail }}</span>
            </p>
            <p v-else-if="!addresses.length" class="empty-address-hint">
              暂无地址，请先到<RouterLink ref="addAddressLinkRef" to="/user/addresses">「地址簿」</RouterLink>添加。
            </p>
          </template>

          <h2>优惠券 / 积分</h2>
          <p class="promo-disclosure">{{ PROMOTION_DISCLOSURES.checkoutPromo }}</p>
          <div class="checkout-promo-controls">
            <label class="checkout-field" for="checkout-coupon">
              <span>优惠券</span>
              <select id="checkout-coupon" ref="couponSelectRef" v-model="selectedCouponId" aria-label="选择优惠券" @change="onInputChanged">
                <option :value="null">不使用优惠券</option>
                <option v-for="c in coupons" :key="c.id" :value="c.id">{{ couponOptionLabel(c) }}</option>
              </select>
            </label>
            <label class="checkout-field" for="checkout-points">
              <span>使用积分</span>
              <input
                id="checkout-points"
                ref="pointsInputRef"
                v-model.number="pointsToUse"
                type="number"
                min="0"
                step="1"
                aria-label="使用积分"
                :aria-invalid="Boolean(pointsError)"
                :aria-describedby="pointsError ? 'checkout-points-error' : undefined"
                @change="onInputChanged"
              />
            </label>
          </div>
          <p v-if="pointsError" id="checkout-points-error" class="inline-error" role="alert">{{ pointsError }}</p>
        </article>

        <div v-if="requoting" class="trade-state" aria-live="polite">正在生成最新结算快照…</div>
        <div v-else-if="quoteError" ref="quoteErrorRef" class="trade-state error" role="alert" tabindex="-1">
          <p>{{ quoteError }}</p>
          <div class="retry-actions">
            <button v-if="selectedAddressId && !addressError && (isBuyNow || itemIds.length)" ref="quoteRetryRef" type="button" class="account-cta ghost" @click="calculate({ focusOnError: true })">重试试算</button>
            <RouterLink v-if="!isBuyNow && !itemIds.length" class="account-cta" to="/cart">返回购物车</RouterLink>
          </div>
        </div>
        <template v-else-if="preview">
          <article v-for="shop in preview.shopGroups" :key="shop.shopId" class="checkout-panel shop-checkout">
            <h2>{{ shop.shopName }}</h2>
            <div v-for="item in shop.items" :key="item.skuId" class="checkout-item">
              <img :src="item.coverUrl" :alt="item.title" />
              <div>
                <strong>{{ item.title }}</strong>
                <small>SKU {{ item.skuCode || item.skuId }} · × {{ item.quantity }}</small>
              </div>
              <span>{{ formatPrice(item.payableAmount) }}</span>
            </div>
            <div v-if="shop.warehousePlans?.length" class="warehouse-plans">
              <h3>履约分仓预案</h3>
              <span v-for="plan in shop.warehousePlans" :key="`${plan.warehouseId}-${plan.skuId}`">
                {{ plan.warehouseName || `仓 ${plan.warehouseId}` }} × {{ plan.quantity }}
              </span>
            </div>
          </article>
          <article v-if="preview.promotionLines?.length" class="checkout-panel">
            <h3>优惠分摊</h3>
            <p v-for="line in preview.promotionLines" :key="`${line.type}-${line.sourceId}`">{{ line.label }}：−{{ formatPrice(line.amount) }}</p>
          </article>
        </template>
      </div>

      <aside class="checkout-summary" aria-label="订单金额摘要">
        <small>ORDER SUMMARY</small>
        <dl v-if="preview">
          <div><dt>商品总额</dt><dd>{{ formatPrice(preview.totalAmount) }}</dd></div>
          <div><dt>优惠抵扣</dt><dd class="discount">−{{ formatPrice(preview.discountAmount) }}</dd></div>
          <div><dt>运费</dt><dd>{{ formatPrice(preview.freightAmount) }}</dd></div>
        </dl>
        <strong aria-live="polite">{{ preview ? formatPrice(preview.payableAmount) : '待试算' }}</strong>
        <div v-if="submitError" ref="submitErrorRef" class="inline-error" role="alert" tabindex="-1">
          <p>{{ submitError }}</p>
          <button type="button" class="text-link" @click="calculate({ rotateKey: true, focusOnError: true })">重新试算后重试</button>
        </div>
        <button type="button" :disabled="!canSubmit" @click="submit">
          {{ submitting ? '提交中…' : requoting ? '正在试算…' : '提交订单' }}
        </button>
      </aside>
    </div>
  </section>
</template>
