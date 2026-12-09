<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter, RouterLink } from 'vue-router'
import { PhMagnifyingGlass as SearchIcon, PhSlidersHorizontal as Sliders, PhArrowRight as ArrowRight } from '@phosphor-icons/vue'
import type { PageResult, ProductSummary } from '@geek-mall/api-types'
import { mallApi } from '../api'
import { isLoggedIn } from '../auth'
import { sellerLabelOf } from '../catalog'
import { focusActionable, formatPrice } from '../utils/trade-helpers'

const route = useRoute(), router = useRouter()
const keyword = ref(String(route.query.keyword ?? ''))
const sort = ref(String(route.query.sort ?? 'comprehensive'))
const priceMin = ref(String(route.query.priceMin ?? ''))
const priceMax = ref(String(route.query.priceMax ?? ''))
type SearchPage = PageResult<ProductSummary> & { querySessionToken?: string }
type Category = { id: number; name: string; children?: Category[] }
const result = ref<SearchPage>({ items: [], page: 1, pageSize: 20, total: 0, hasNext: false })
const loading = ref(false), error = ref('')
const signedIn = isLoggedIn()
const personalized = ref(false)
const categories = ref<Category[]>([])
const preferred = ref<number[]>([])
const preferenceChanged = ref(false)
const preferenceError = ref('')
const preferenceNotice = ref('')
const resetting = ref(false)
let requestNumber = 0
let submittedQuery = ''

function flatten(nodes: Category[], indent = ''): Category[] {
  return nodes.flatMap(({ id, name, children }) => [{ id, name: indent + name }, ...flatten(children || [], indent + '　')])
}

async function togglePersonalization() {
  if (personalized.value && !categories.value.length) {
    preferenceError.value = ''
    void mallApi.request<Category[]>('/api/v1/products/categories/tree')
      .then(rows => { categories.value = flatten(rows) })
      .catch(() => { preferenceError.value = '分类暂时无法加载' })
  }
  await load()
}

async function resetPersonalization() {
  resetting.value = true
  preferenceError.value = ''
  preferenceNotice.value = ''
  try {
    await mallApi.request('/api/v1/search/personalization', { method: 'DELETE' })
    personalized.value = false
    preferred.value = []
    preferenceChanged.value = false
    preferenceNotice.value = '已清除分类偏好'
    await load()
  } catch (reason) {
    preferenceError.value = reason instanceof Error ? reason.message : '清除分类偏好失败'
  } finally {
    resetting.value = false
  }
}
const keywordInputRef = ref<HTMLInputElement | null>(null)
const priceMinInputRef = ref<HTMLInputElement | null>(null)
const priceMaxInputRef = ref<HTMLInputElement | null>(null)
const title = computed(() => keyword.value ? `“${keyword.value}” 的搜索结果` : '全部数码好物')
const hasFilters = computed(() =>
  Boolean(keyword.value.trim() || priceMin.value.trim() || priceMax.value.trim() || sort.value !== 'comprehensive')
)

async function validatePriceRange(): Promise<boolean> {
  const minStr = priceMin.value.trim()
  const maxStr = priceMax.value.trim()
  const minVal = minStr ? Number(minStr) : null
  const maxVal = maxStr ? Number(maxStr) : null

  if (minStr && (minVal === null || !Number.isFinite(minVal) || minVal < 0)) {
    error.value = '最低价需为不小于 0 的有效数字'
    await focusActionable(() => priceMinInputRef.value)
    return false
  }
  if (maxStr && (maxVal === null || !Number.isFinite(maxVal) || maxVal < 0)) {
    error.value = '最高价需为不小于 0 的有效数字'
    await focusActionable(() => priceMaxInputRef.value)
    return false
  }
  if (minVal !== null && maxVal !== null && minVal > maxVal) {
    error.value = '最低价不能高于最高价，请调整价格区间'
    await focusActionable(() => priceMinInputRef.value)
    return false
  }
  return true
}

async function load(page = 1) {
  error.value = ''
  if (!(await validatePriceRange())) return
  loading.value = true
  const request = ++requestNumber
  const params = new URLSearchParams({ page: String(page), pageSize: '20', sort: sort.value })
  if (keyword.value.trim()) params.set('keyword', keyword.value.trim())
  if (route.query.categoryId) params.set('categoryId', String(route.query.categoryId))
  if (route.query.shopId) params.set('shopId', String(route.query.shopId))
  if (priceMin.value.trim()) params.set('priceMin', priceMin.value.trim())
  if (priceMax.value.trim()) params.set('priceMax', priceMax.value.trim())
  const identity = new URLSearchParams(params)
  identity.delete('page')
  const query = identity.toString()
  const optIn = signedIn && personalized.value && sort.value === 'comprehensive'
  const token = query === submittedQuery ? result.value.querySessionToken : undefined
  if (optIn && page > 1 && !token) {
    error.value = '个性化结果已过期，请重新搜索'
    loading.value = false
    return
  }
  const criteria = {
    keyword: params.get('keyword') || undefined,
    categoryId: params.has('categoryId') ? Number(params.get('categoryId')) : undefined,
    shopId: params.has('shopId') ? Number(params.get('shopId')) : undefined,
    priceMin: params.has('priceMin') ? Number(params.get('priceMin')) : undefined,
    priceMax: params.has('priceMax') ? Number(params.get('priceMax')) : undefined,
    sort: 'comprehensive',
    page: 1,
    pageSize: 20,
    ...(preferenceChanged.value && preferred.value.length ? { preferredCategoryIds: preferred.value } : {})
  }
  try {
    const response = optIn
      ? await mallApi.request<SearchPage>('/api/v1/search/personalized', {
        method: 'POST',
        body: JSON.stringify(page === 1 ? criteria : { page, querySessionToken: token })
      })
      : await mallApi.request<SearchPage>(`/api/v1/search/products?${params}`)
    if (request !== requestNumber) return
    if (optIn && page === 1) preferenceChanged.value = false
    result.value = response
    submittedQuery = query
  } catch (reason) {
    if (request !== requestNumber) return
    error.value = reason instanceof Error ? reason.message : '搜索服务暂不可用'
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

async function submit() {
  if (!(await validatePriceRange())) return
  await router.replace({
    path: '/search',
    query: {
      ...route.query,
      keyword: keyword.value.trim() || undefined,
      sort: sort.value,
      priceMin: priceMin.value.trim() || undefined,
      priceMax: priceMax.value.trim() || undefined
    }
  })
  await load()
}

async function resetFilters() {
  keyword.value = ''
  sort.value = 'comprehensive'
  priceMin.value = ''
  priceMax.value = ''
  error.value = ''
  await router.replace({ path: '/search', query: {} })
  await load()
  await focusActionable(() => keywordInputRef.value)
}

watch(() => route.query.keyword, value => { keyword.value = String(value ?? ''); void load() })
onMounted(() => load())
</script>

<template>
  <section class="catalog-page">
    <header class="catalog-hero"><p>CURATED TECH / REAL-TIME INDEX</p><h1>{{ title }}</h1><span>来自 Elasticsearch 的实时商品索引，可按价格、销量与评分筛选。</span></header>
    <form class="catalog-toolbar" role="search" aria-label="商品搜索与筛选" @submit.prevent="submit">
      <label class="catalog-search" for="search-keyword">
        <SearchIcon :size="20" aria-hidden="true" />
        <span class="sr-only">搜索关键词</span>
        <input id="search-keyword" ref="keywordInputRef" v-model="keyword" type="search" placeholder="试试：轻薄本、MiniLED、32GB" />
      </label>
      <label for="search-price-min">
        <span>最低价</span>
        <input id="search-price-min" ref="priceMinInputRef" v-model="priceMin" inputmode="decimal" placeholder="¥ 0" />
      </label>
      <label for="search-price-max">
        <span>最高价</span>
        <input id="search-price-max" ref="priceMaxInputRef" v-model="priceMax" inputmode="decimal" placeholder="不限" />
      </label>
      <label for="search-sort">
        <span>排序</span>
        <select id="search-sort" v-model="sort" @change="submit">
          <option value="comprehensive">综合推荐</option>
          <option value="sales">销量优先</option>
          <option value="priceAsc">价格从低到高</option>
          <option value="priceDesc">价格从高到低</option>
          <option value="rating">评分优先</option>
        </select>
      </label>
      <button type="submit"><Sliders :size="18" aria-hidden="true" />应用筛选</button>
    </form>
    <section v-if="signedIn" class="search-preferences" aria-label="搜索个性化">
      <label><input v-model="personalized" type="checkbox" :disabled="resetting" @change="togglePersonalization" /> 使用个性化排序</label>
      <template v-if="personalized">
        <label v-if="categories.length">偏好分类
          <select v-model="preferred" multiple size="3" :disabled="resetting" @change="preferenceChanged = true">
            <option v-for="category in categories" :key="category.id" :value="category.id">{{ category.name }}</option>
          </select>
        </label>
        <button v-if="categories.length" type="button" class="account-cta ghost" :disabled="!preferred.length || resetting || sort !== 'comprehensive'" @click="load(1)">应用分类偏好</button>
        <span v-if="sort !== 'comprehensive'">当前按所选顺序排列。</span>
      </template>
      <button type="button" class="account-cta ghost" :disabled="resetting" @click="resetPersonalization">清除分类偏好</button>
      <p v-if="preferenceNotice" role="status">{{ preferenceNotice }}</p>
      <p v-if="preferenceError" role="alert">{{ preferenceError }}</p>
    </section>
    <div class="catalog-state" aria-live="polite">
      <span v-if="loading">正在检索商品索引…</span>
      <div v-else-if="error" class="inline-error-row" role="alert">
        <strong>{{ error }}</strong>
        <button type="button" class="account-cta ghost" @click="load(1)">重试</button>
        <button v-if="hasFilters" type="button" class="account-cta ghost" @click="resetFilters">清空筛选</button>
      </div>
      <span v-else>共 {{ result.total }} 件商品</span>
    </div>
    <div v-if="!loading && !error && result.items.length" class="product-grid">
      <RouterLink
        v-for="product in result.items"
        :key="product.id"
        class="product-tile"
        :to="{ path: `/product/${product.id}`, query: { from: route.fullPath } }"
      >
        <div><img :src="product.coverUrl" :alt="product.title" loading="lazy" /></div><small>{{ product.brandName }} · {{ product.shopName }}</small><h2>{{ product.title }}</h2><p>{{ product.subtitle }}</p>
        <div class="seller-tags"><span class="seller-tag">{{ sellerLabelOf(product) }}</span><span v-if="product.ownBrand" class="seller-tag own">自有品牌</span></div>
        <footer><strong>{{ formatPrice(product.minPrice) }}</strong><span>{{ product.rating }} 分 · 已售 {{ product.salesCount }}<ArrowRight :size="17" aria-hidden="true" /></span></footer>
      </RouterLink>
    </div>
    <nav v-if="!loading && !error && result.items.length && (result.page > 1 || result.hasNext)" class="search-preferences" aria-label="搜索结果分页">
      <button class="account-cta ghost" type="button" :disabled="result.page <= 1" @click="load(result.page - 1)">上一页</button>
      <span>第 {{ result.page }} 页</span>
      <button class="account-cta ghost" type="button" :disabled="!result.hasNext" @click="load(result.page + 1)">下一页</button>
    </nav>
    <div v-if="!result.items.length && !loading && !error" class="empty-catalog">
      <SearchIcon :size="34" aria-hidden="true" />
      <h2>暂时没有匹配商品</h2>
      <p>尝试减少筛选条件，或搜索更宽泛的型号与品类。</p>
      <div class="retry-actions">
        <button v-if="hasFilters" type="button" class="account-cta ghost" @click="resetFilters">清空筛选条件</button>
        <RouterLink class="account-cta" to="/">返回首页</RouterLink>
      </div>
    </div>
  </section>
</template>
