<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter, RouterLink } from 'vue-router'
import { PhHeart as Heart, PhStorefront as Storefront, PhShieldCheck as Shield, PhTruck as Truck } from '@phosphor-icons/vue'
import type { ProductDetail } from '@geek-mall/api-types'
import { mallApi } from '../api'
import { tradeApi } from '../api/trade'
import { requireAuth } from '../auth'
import { useCartSummaryStore } from '../stores/cart-summary'
import { productCover } from '../catalog/covers'
import { PROMOTION_DISCLOSURES, focusActionable, formatPrice } from '../utils/trade-helpers'

const route = useRoute()
const router = useRouter()
const cartStore = useCartSummaryStore()
const product = ref<ProductDetail | null>(null)
const selectedSku = ref<number | null>(null)
const quantity = ref(1)
const loading = ref(true)
const error = ref('')
const notice = ref('')
const actionError = ref('')
const addedToCart = ref(false)
const adding = ref(false)
const actionErrorRef = ref<HTMLElement | null>(null)
const skuFieldsetRef = ref<HTMLElement | null>(null)
const sku = computed(() => product.value?.skus.find(item => item.id === selectedSku.value) ?? product.value?.skus[0])
const skuLabel = computed(() => {
  if (!sku.value) return ''
  return sku.value.saleAttributes?.map(attr => attr.value).join(' / ') || sku.value.skuCode
})
const hasDiscountNote = computed(() => {
  if (!sku.value) return false
  return Number(sku.value.marketPrice) > Number(sku.value.salePrice)
})

async function load() {
  loading.value = true
  error.value = ''
  notice.value = ''
  actionError.value = ''
  addedToCart.value = false
  try {
    product.value = await mallApi.request<ProductDetail>(`/api/v1/products/spus/${route.params.spuId}`)
    selectedSku.value = product.value.skus[0]?.id ?? null
    quantity.value = 1
  } catch (e) {
    product.value = null
    error.value = e instanceof Error ? e.message : '商品加载失败'
  } finally {
    loading.value = false
  }
}

function selectSku(skuId: number) {
  selectedSku.value = skuId
  notice.value = ''
  actionError.value = ''
}

async function favorite() {
  notice.value = ''
  actionError.value = ''
  if (!requireAuth(router, { mode: 'register', reason: 'cart', redirect: route.fullPath })) return
  try {
    await mallApi.request(`/api/v1/user/favorites/${route.params.spuId}`, { method: 'POST' })
    notice.value = '已加入收藏'
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : '收藏失败'
    await focusActionable(() => actionErrorRef.value)
  }
}

async function addToCart() {
  if (!sku.value) {
    actionError.value = '请先选择商品规格'
    await focusActionable(() => skuFieldsetRef.value?.querySelector('button'), () => actionErrorRef.value)
    return
  }
  notice.value = ''
  actionError.value = ''
  if (!requireAuth(router, {
    mode: 'register',
    reason: 'cart',
    redirect: route.fullPath
  })) return
  adding.value = true
  try {
    const qty = Math.max(1, Math.floor(quantity.value || 1))
    const result = await tradeApi.addCart(sku.value.id, qty)
    await cartStore.refresh()
    addedToCart.value = true
    notice.value = `已加入购物车（${skuLabel.value || '已选规格'}），购物车共 ${result.itemCount} 件`
  } catch (e) {
    addedToCart.value = false
    actionError.value = e instanceof Error ? e.message : '加购失败'
    await focusActionable(() => actionErrorRef.value)
  } finally {
    adding.value = false
  }
}

async function buyNow() {
  if (!sku.value) {
    actionError.value = '请先选择商品规格'
    await focusActionable(() => skuFieldsetRef.value?.querySelector('button'), () => actionErrorRef.value)
    return
  }
  notice.value = ''
  actionError.value = ''
  if (!requireAuth(router, {
    mode: 'register',
    reason: 'buy',
    redirect: route.fullPath
  })) return
  const qty = Math.max(1, Math.floor(quantity.value || 1))
  await router.push({
    path: '/checkout',
    query: {
      mode: 'buyNow',
      skuId: String(sku.value.id),
      quantity: String(qty)
    }
  })
}

watch(() => route.params.spuId, load)
onMounted(load)
</script>

<template>
  <section class="product-page">
    <div v-if="loading" class="detail-state" aria-live="polite">正在载入商品资料…</div>
    <div v-else-if="error" class="detail-state error" role="alert">
      <p>{{ error }}</p>
      <div class="retry-actions">
        <button type="button" class="account-cta ghost" @click="load">重试加载</button>
        <RouterLink class="account-cta" to="/search">继续购物</RouterLink>
      </div>
    </div>
    <template v-else-if="product">
      <div class="product-visual"><img :src="productCover(product.id, product.coverUrl)" :alt="product.title" /></div>
      <article class="product-buy">
        <p>{{ product.brandName }} / {{ product.categoryName }}</p>
        <h1>{{ product.title }}</h1>
        <h2>{{ product.subtitle }}</h2>
        <div class="seller-tags detail-tags">
          <span class="seller-tag">{{ product.sellerLabel || '第三方店铺' }}</span>
          <span v-if="product.ownBrand" class="seller-tag own">自有品牌</span>
          <span class="seller-tag mute">{{ product.deliveryHint || '多仓发货' }}</span>
        </div>
        <div class="detail-price-box">
          <div class="detail-price" aria-live="polite">
            <small>销售价</small>
            <strong>{{ formatPrice(sku?.salePrice ?? product.minPrice) }}</strong>
            <del v-if="hasDiscountNote && sku">{{ formatPrice(sku.marketPrice) }}</del>
          </div>
          <p class="price-promo-note">
            {{ PROMOTION_DISCLOSURES.productPricing(skuLabel) }}
          </p>
        </div>
        <fieldset ref="skuFieldsetRef">
          <legend>选择规格</legend>
          <button
            v-for="item in product.skus"
            :key="item.id"
            type="button"
            :aria-pressed="selectedSku === item.id"
            :class="{ active: selectedSku === item.id }"
            @click="selectSku(item.id)"
          >
            <b>{{ item.saleAttributes.map(attr => attr.value).join(' / ') || item.skuCode }}</b>
            <span>{{ formatPrice(item.salePrice) }}</span>
          </button>
        </fieldset>
        <div class="product-qty-row">
          <span id="product-qty-label">购买数量</span>
          <div class="quantity-stepper" role="group" aria-labelledby="product-qty-label">
            <button type="button" aria-label="减少数量" :disabled="quantity <= 1" @click="quantity = Math.max(1, quantity - 1)">−</button>
            <span aria-live="polite">{{ quantity }}</span>
            <button type="button" aria-label="增加数量" @click="quantity += 1">＋</button>
          </div>
        </div>
        <div class="buy-actions three">
          <button type="button" @click="favorite"><Heart :size="20" aria-hidden="true" />收藏</button>
          <button type="button" :disabled="adding" @click="addToCart">加入购物车</button>
          <button type="button" :disabled="adding" @click="buyNow">立即购买</button>
        </div>
        <p v-if="actionError" ref="actionErrorRef" class="inline-error" role="alert" tabindex="-1">{{ actionError }}</p>
        <div v-if="notice" class="action-notice-box" role="status" aria-live="polite">
          <p class="action-notice">{{ notice }}</p>
          <div v-if="addedToCart" class="return-links">
            <RouterLink class="text-link" to="/cart">去购物车结算</RouterLink>
            <RouterLink class="text-link" to="/search">继续购物</RouterLink>
          </div>
        </div>
        <ul>
          <li><Shield :size="19" aria-hidden="true" />{{ product.sellerLabel || '正品保障' }} · 品牌授权</li>
          <li><Truck :size="19" aria-hidden="true" />{{ product.deliveryHint || '多仓发货' }} · 配送进度透明</li>
        </ul>
      </article>
      <aside class="shop-summary" aria-label="店铺信息">
        <img :src="product.shopLogo" alt="" />
        <div>
          <small>由此店铺销售 · {{ product.sellerLabel }}</small>
          <h2>{{ product.shopName }}</h2>
          <span>{{ product.shopScore }} 分</span>
        </div>
        <RouterLink :to="`/shop/${product.shopId}`"><Storefront :size="18" aria-hidden="true" />进入店铺</RouterLink>
      </aside>
      <article class="product-story">
        <nav aria-label="商品详情导航">
          <a href="#details">商品详情</a>
          <a href="#parameters">规格参数</a>
          <a href="#service">服务说明</a>
        </nav>
        <section id="details" v-html="product.descriptionHtml"></section>
        <section id="parameters">
          <h2>规格参数</h2>
          <dl>
            <div v-for="attr in product.attributes" :key="attr.id">
              <dt>{{ attr.name }}</dt>
              <dd>{{ attr.value }}{{ attr.unit ?? '' }}</dd>
            </div>
          </dl>
        </section>
        <section id="service">
          <h2>包装与服务</h2>
          <p>{{ product.packageList }}</p>
          <p>{{ product.serviceDesc }}</p>
        </section>
      </article>
    </template>
  </section>
</template>
