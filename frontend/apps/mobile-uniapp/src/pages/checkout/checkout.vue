<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import type { CheckoutPayload } from '@geek-mall/api-types'
import { isLoggedIn, mobileApi } from '../../api'
import { scrollFocusedIntoView } from '../../utils/keyboard'
import { formatCny } from '../../utils/status'

type MobileAddress = {
  id: number
  receiver: string
  mobile: string
  regionCode?: string
  regionName?: string
  detail: string
  isDefault?: boolean
}

type MobileCoupon = {
  id: number
  name: string
  discountAmount: number
  status: string
}

const isBuyNow = ref(false)
const directSkuId = ref(0)
const directQuantity = ref(1)
const itemIds = ref<number[]>([])

const addresses = ref<MobileAddress[]>([])
const addressLoading = ref(true)
const addressError = ref('')
const addressId = ref<number | null>(null)
const addressExpanded = ref(false)

const coupons = ref<MobileCoupon[]>([])
const selectedCouponId = ref<number | null>(null)
const pointsToUse = ref(0)
const keyboardFocused = ref(false)

const preview = ref<CheckoutPayload | null>(null)
const requoting = ref(false)
const quoteError = ref('')
const submitting = ref(false)
const submitError = ref('')
const idempotencyKey = ref(newKey())
let quoteSeq = 0

function newKey() {
  return `m-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

const selectedAddress = computed(() => addresses.value.find(a => a.id === addressId.value) ?? null)
const selectedCouponLabel = computed(() => {
  if (!selectedCouponId.value) return '不使用优惠券'
  const c = coupons.value.find(item => item.id === selectedCouponId.value)
  return c ? `${c.name} (-¥${c.discountAmount})` : '不使用优惠券'
})
const canSubmit = computed(() =>
  !addressLoading.value &&
  !addressError.value &&
  !requoting.value &&
  !submitting.value &&
  !quoteError.value &&
  Boolean(addressId.value) &&
  Boolean(preview.value?.checkoutToken)
)

function invalidateQuote(rotateIntentKey = false) {
  preview.value = null
  quoteError.value = ''
  submitError.value = ''
  if (rotateIntentKey) {
    idempotencyKey.value = newKey()
  }
}

async function loadAddresses() {
  if (!isLoggedIn()) {
    addressLoading.value = false
    return
  }
  addressLoading.value = true
  addressError.value = ''
  try {
    addresses.value = await mobileApi.request<MobileAddress[]>('/api/v1/user/addresses')
    const def = addresses.value.find(a => a.isDefault) || addresses.value[0]
    addressId.value = def?.id ?? null
  } catch (e) {
    addresses.value = []
    addressId.value = null
    addressError.value = e instanceof Error ? e.message : '收货地址加载失败'
  } finally {
    addressLoading.value = false
  }
  try {
    const list = await mobileApi.request<MobileCoupon[]>('/api/v1/marketing/coupons/mine')
    coupons.value = (list || []).filter(c => c.status === 'UNUSED')
  } catch {
    coupons.value = []
  }
}

async function calculate(opts: { rotateKey?: boolean } = {}) {
  invalidateQuote(Boolean(opts.rotateKey))
  if (addressError.value) return
  if (!addressId.value || !selectedAddress.value) {
    quoteError.value = '请先选择收货地址'
    return
  }
  if (!isBuyNow.value && !itemIds.value.length) {
    quoteError.value = '缺少需要结算的商品'
    return
  }
  const seq = ++quoteSeq
  requoting.value = true
  quoteError.value = ''
  try {
    const addr = selectedAddress.value
    const body: Record<string, unknown> = {
      addressId: addressId.value,
      receiver: addr.receiver,
      mobile: addr.mobile,
      regionCode: addr.regionCode || '310000',
      addressDetail: addr.detail,
      deliveryMethod: 'EXPRESS',
      userCouponId: selectedCouponId.value,
      pointsToUse: pointsToUse.value > 0 ? pointsToUse.value : null
    }
    if (isBuyNow.value) {
      body.source = 'BUY_NOW'
      body.directItem = { skuId: directSkuId.value, quantity: directQuantity.value }
    } else {
      body.source = 'CART'
      body.cartItemIds = itemIds.value
    }
    const result = await mobileApi.request<CheckoutPayload>('/api/v1/trade/checkout/preview', {
      method: 'POST',
      body
    })
    if (seq !== quoteSeq) return
    preview.value = result
  } catch (e) {
    if (seq !== quoteSeq) return
    preview.value = null
    quoteError.value = e instanceof Error ? e.message : '结算试算失败'
  } finally {
    if (seq === quoteSeq) {
      requoting.value = false
    }
  }
}

async function retryAddresses() {
  await loadAddresses()
  if (!addressError.value && addressId.value) {
    await calculate({ rotateKey: true })
  }
}

async function submit() {
  if (!canSubmit.value || !preview.value?.checkoutToken || !addressId.value) return
  submitting.value = true
  submitError.value = ''
  try {
    const order = await mobileApi.request<{ orderNo: string }>('/api/v1/trade/orders', {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey.value },
      body: { checkoutToken: preview.value.checkoutToken, addressId: addressId.value }
    })
    uni.redirectTo({ url: `/pages/payment/payment?orderNo=${encodeURIComponent(order.orderNo)}` })
  } catch (e) {
    submitError.value = e instanceof Error ? e.message : '下单失败'
  } finally {
    submitting.value = false
  }
}

function selectAddressItem(id: number) {
  addressId.value = id
  addressExpanded.value = false
  void calculate({ rotateKey: true })
}

function onAddressPick(e: { detail: { value: string } }) {
  const idx = Number(e.detail.value)
  const picked = addresses.value[idx]
  if (picked) selectAddressItem(picked.id)
}

function onCouponPick(e: { detail: { value: string } }) {
  const idx = Number(e.detail.value)
  selectedCouponId.value = idx <= 0 ? null : (coupons.value[idx - 1]?.id ?? null)
  void calculate({ rotateKey: true })
}

function onPointsFocus(e: unknown) {
  keyboardFocused.value = true
  scrollFocusedIntoView(e)
}

function applyPoints() {
  keyboardFocused.value = false
  if (pointsToUse.value < 0 || Number.isNaN(pointsToUse.value)) {
    pointsToUse.value = 0
  }
  pointsToUse.value = Math.floor(pointsToUse.value)
  void calculate({ rotateKey: true })
}

function onPointsBlur() {
  applyPoints()
}

function goAddress() {
  uni.navigateTo({ url: '/pages/address/address' })
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

onLoad(async (q) => {
  isBuyNow.value = q?.mode === 'buyNow' && Number(q?.skuId) > 0
  directSkuId.value = Math.max(0, Number(q?.skuId) || 0)
  directQuantity.value = Math.max(1, Math.floor(Number(q?.quantity) || 1))
  itemIds.value = String(q?.items || '').split(',').filter(Boolean).map(Number).filter(n => n > 0)
  await loadAddresses()
  if (isLoggedIn() && !addressError.value && addressId.value) {
    await calculate()
  }
})
</script>

<template>
  <view class="page checkout-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>请先登录后确认订单</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <view v-else-if="addressLoading" class="empty">加载收货地址中…</view>
    <template v-else>
      <view class="card">
        <view class="card-head">
          <text class="h">收货地址</text>
          <text v-if="addresses.length > 1" class="link" @click="addressExpanded = !addressExpanded">
            {{ addressExpanded ? '收起地址列表' : `切换地址 (${addresses.length})` }}
          </text>
        </view>
        <view v-if="addressError" class="state-box">
          <text class="warn">{{ addressError }}</text>
          <view class="btn-retry" @click="retryAddresses">重试加载地址</view>
        </view>
        <template v-else-if="addresses.length">
          <picker
            :range="addresses.map(a => `${a.receiver} ${a.mobile} · ${a.regionName || ''}${a.detail}`)"
            @change="onAddressPick"
          >
            <view class="picker">
              <view v-if="selectedAddress" class="addr-top">
                <text class="addr-main">{{ selectedAddress.receiver }} · {{ selectedAddress.mobile }}</text>
                <text v-if="selectedAddress.isDefault" class="addr-badge">默认</text>
              </view>
              <text v-if="selectedAddress" class="muted addr-detail">
                {{ selectedAddress.regionName || '' }} {{ selectedAddress.detail }}
              </text>
              <text v-else class="muted">请选择收货地址</text>
            </view>
          </picker>

          <view v-if="addressExpanded" class="addr-options">
            <view
              v-for="addr in addresses"
              :key="addr.id"
              class="addr-option"
              :class="{ active: addr.id === addressId }"
              @click="selectAddressItem(addr.id)"
            >
              <text class="addr-main">{{ addr.receiver }} · {{ addr.mobile }}</text>
              <text class="muted addr-detail">{{ addr.regionName || '' }} {{ addr.detail }}</text>
            </view>
          </view>
        </template>
        <text v-else class="warn" style="display:block;margin-top:12rpx">暂无地址，请先到「收货地址」添加</text>
        <view class="link action-link" @click="goAddress">管理地址</view>
      </view>

      <view class="card">
        <text class="h">优惠券 / 积分</text>
        <picker
          :range="['不使用优惠券', ...coupons.map(c => `${c.name} (-¥${c.discountAmount})`)]"
          @change="onCouponPick"
        >
          <view class="picker">{{ selectedCouponLabel }}</view>
        </picker>
        <view class="points-row">
          <text class="muted">使用积分</text>
          <view class="points-controls">
            <input
              v-model.number="pointsToUse"
              type="number"
              class="points-input"
              @focus="onPointsFocus"
              @blur="onPointsBlur"
            />
            <text class="points-apply" @click="applyPoints">应用</text>
          </view>
        </view>
      </view>

      <view v-if="requoting" class="card">
        <text class="muted">正在生成最新结算快照…</text>
      </view>
      <view v-else-if="quoteError" class="card">
        <text class="warn">{{ quoteError }}</text>
        <view v-if="addressId && !addressError" class="btn-retry" @click="calculate()">重试试算</view>
      </view>
      <view v-else-if="preview" class="card">
        <text class="h">应付 {{ formatCny(preview.payableAmount) }}</text>
        <text class="muted" style="display:block;margin-top:8rpx">
          商品 {{ formatCny(preview.totalAmount) }} · 优惠 {{ formatCny(preview.discountAmount) }} · 运费 {{ formatCny(preview.freightAmount) }}
        </text>
        <view v-for="group in preview.shopGroups" :key="group.shopId" class="shop-box">
          <text class="shop-title">{{ group.shopName }}</text>
          <view v-for="item in group.items" :key="item.skuId" class="item-row">
            <text class="item-name">{{ item.title }} × {{ item.quantity }}</text>
            <text class="item-price">{{ formatCny(item.payableAmount) }}</text>
          </view>
        </view>
      </view>

      <text v-if="submitError" class="warn submit-error">{{ submitError }}</text>

      <view class="checkout-footer" :class="{ 'keyboard-safe-static': keyboardFocused }">
        <view class="footer-summary">
          <text class="muted">实付金额</text>
          <text class="footer-price">{{ preview ? formatCny(preview.payableAmount) : '—' }}</text>
        </view>
        <view class="btn-primary footer-submit" :class="{ disabled: !canSubmit }" @click="submit">
          {{ submitting ? '提交中…' : requoting ? '正在试算…' : '提交订单' }}
        </view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.checkout-page {
  padding-bottom: calc(164rpx + env(safe-area-inset-bottom));
  overflow-x: hidden;
}
.card-head { display: flex; align-items: center; justify-content: space-between; gap: 12rpx; }
.h { font-size: 30rpx; font-weight: 700; }
.picker { margin-top: 16rpx; padding: 20rpx; background: #f0f2f4; border-radius: 14rpx; }
.addr-top { display: flex; align-items: center; justify-content: space-between; gap: 12rpx; }
.addr-main { display: block; font-weight: 700; color: #191919; word-break: break-word; }
.addr-badge {
  padding: 2rpx 12rpx; border-radius: 999rpx; background: #fff3ec; color: #ff6a2b; font-size: 20rpx; font-weight: 700; flex-shrink: 0;
}
.addr-detail { display: block; margin-top: 6rpx; font-size: 24rpx; line-height: 1.45; word-break: break-word; }
.addr-options { margin-top: 14rpx; display: flex; flex-direction: column; gap: 10rpx; }
.addr-option {
  padding: 16rpx 18rpx; border-radius: 12rpx; border: 2rpx solid #e2e8f0; background: #f8fafc;
}
.addr-option.active { border-color: #ff6a2b; background: #fff7ed; }
.link { color: #ff6a2b; font-size: 26rpx; font-weight: 600; }
.action-link { margin-top: 16rpx; display: inline-block; }
.state-box { margin-top: 12rpx; display: flex; flex-direction: column; align-items: flex-start; gap: 12rpx; }
.cta-inline { min-width: 220rpx; padding: 0 36rpx; }
.btn-retry {
  display: inline-flex; margin-top: 8rpx; padding: 12rpx 24rpx;
  border-radius: 999rpx; border: 2rpx solid #191919; font-size: 26rpx; font-weight: 600;
}
.points-row { display: flex; align-items: center; justify-content: space-between; gap: 12rpx; margin-top: 16rpx; }
.points-controls { display: flex; align-items: center; gap: 10rpx; }
.points-input {
  width: 180rpx; min-height: 68rpx; padding: 0 16rpx; background: #f0f2f4; border-radius: 12rpx; text-align: right;
}
.points-apply {
  padding: 12rpx 20rpx; border-radius: 12rpx; background: #17191c; color: #fff; font-size: 24rpx; font-weight: 600;
}
.shop-box { margin-top: 16rpx; padding-top: 14rpx; border-top: 1rpx solid #e8ebef; }
.shop-title { font-weight: 700; font-size: 26rpx; }
.item-row { display: flex; justify-content: space-between; gap: 16rpx; margin-top: 8rpx; font-size: 26rpx; }
.item-name { flex: 1; min-width: 0; word-break: break-word; }
.item-price { flex-shrink: 0; font-weight: 600; }
.submit-error { display: block; margin: 0 24rpx 16rpx; }
.checkout-footer {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16rpx;
  padding: 16rpx 24rpx calc(16rpx + env(safe-area-inset-bottom));
  background: rgba(255, 255, 255, 0.98);
  border-top: 1px solid #eef1f3;
  box-shadow: 0 -8rpx 24rpx rgba(23, 25, 28, 0.06);
  box-sizing: border-box;
}
.checkout-footer.keyboard-safe-static {
  position: static;
  margin: 20rpx 24rpx 0;
  border-radius: 24rpx;
  border-top: 0;
  box-shadow: 0 8rpx 28rpx rgba(23, 25, 28, 0.04);
}
.footer-summary { display: flex; flex-direction: column; }
.footer-price { font-size: 34rpx; font-weight: 800; color: #ff6a2b; }
.footer-submit { margin: 0; min-width: 240rpx; background: #ff6a2b; }
</style>
