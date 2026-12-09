<script setup lang="ts">
import { computed, ref } from 'vue'
import { isLoggedIn, mobileApi } from '../../api'
import { productCover } from '../../covers'
import { scrollFocusedIntoView } from '../../utils/keyboard'
import { formatCny } from '../../utils/status'

type AiProductCard = {
  id: number
  title: string
  subtitle?: string
  coverUrl: string
  minPrice?: number
  brandName?: string
  sellerLabel?: string
}

type AiMessage = {
  id: string
  role: 'user' | 'assistant' | 'system'
  content: string
  agent?: string
  products?: AiProductCard[]
  degraded?: boolean
  error?: string
  requestText?: string
}

type QuickPrompt = {
  label: string
  prompt: string
  scene: 'GUIDE' | 'ORDER_LOGISTICS' | 'AFTERSALE'
}

const QUICK_PROMPTS: QuickPrompt[] = [
  { label: '8000元办公本对比', prompt: '8000 元内轻薄办公本对比推荐', scene: 'GUIDE' },
  { label: '旗舰手机怎么选', prompt: '5000-7000 元影像与折叠旗舰手机对比', scene: 'GUIDE' },
  { label: '100W 氮化镓选购', prompt: '100W 氮化镓充电器怎么选？和桌面扩展坞怎么搭', scene: 'GUIDE' },
  { label: '查我的订单与物流', prompt: '帮我查看最近一笔订单的状态和物流进度', scene: 'ORDER_LOGISTICS' },
  { label: '售后退款规则说明', prompt: '请解释极客商城仅退款与退货退款的适用条件', scene: 'AFTERSALE' }
]

const PRODUCT_CARD_TOOLS = new Set(['search_products', 'compare_products', 'get_product_detail'])

const input = ref('')
const conversationNo = ref('')
const sending = ref(false)
const keyboardFocused = ref(false)
const messages = ref<AiMessage[]>([
  {
    id: 'welcome',
    role: 'system',
    content: '移动端智能导购已连接商城知识库与商品目录，支持预算对比、参数推荐及个人订单/售后规则说明；选中推荐商品可直接进入详情加购下单。'
  }
])

const hasUserMessages = computed(() => messages.value.some(m => m.role === 'user'))

function newRequestId(): string {
  return `m-ai-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : null
}

function toProductCard(raw: Record<string, unknown>): AiProductCard | null {
  const id = Number(raw.id ?? raw.spuId)
  if (!Number.isFinite(id) || id <= 0) return null
  return {
    id,
    title: String(raw.title || raw.name || `商品 #${id}`),
    subtitle: raw.subtitle ? String(raw.subtitle) : undefined,
    coverUrl: productCover(id, raw.coverUrl ? String(raw.coverUrl) : undefined),
    minPrice: Number.isFinite(Number(raw.minPrice ?? raw.price ?? raw.salePrice))
      ? Number(raw.minPrice ?? raw.price ?? raw.salePrice)
      : undefined,
    brandName: raw.brandName ? String(raw.brandName) : undefined,
    sellerLabel: raw.sellerLabel ? String(raw.sellerLabel) : undefined
  }
}

function extractProducts(tools?: Array<Record<string, unknown>>): AiProductCard[] {
  const out = new Map<number, AiProductCard>()
  for (const tool of tools || []) {
    const name = String(tool.toolName || '')
    if (!PRODUCT_CARD_TOOLS.has(name)) continue
    const result = asRecord(tool.result) || tool
    if (name === 'search_products') {
      const data = asRecord(result.data)
      const list = Array.isArray(data?.items) ? data?.items : []
      for (const row of list) {
        const rec = asRecord(row)
        const card = rec ? toProductCard(asRecord(rec.detail) || rec) : null
        if (card) out.set(card.id, card)
      }
    } else if (name === 'compare_products') {
      const list = Array.isArray(result.items) ? result.items : []
      for (const row of list) {
        const rec = asRecord(row)
        const card = rec ? toProductCard(asRecord(rec.detail) || rec) : null
        if (card) out.set(card.id, card)
      }
    } else if (name === 'get_product_detail') {
      const data = asRecord(result.data)
      const card = data ? toProductCard(data) : null
      if (card) out.set(card.id, card)
    }
  }
  return [...out.values()].slice(0, 6)
}

async function ensureConversation(scene: string) {
  if (conversationNo.value) return conversationNo.value
  const data = await mobileApi.request<{ conversationNo: string }>('/api/v1/ai/conversations', {
    method: 'POST',
    body: { scene, context: { page: '/pages/ai/ai', client: 'MOBILE' } }
  })
  conversationNo.value = data.conversationNo
  return conversationNo.value
}

async function sendPrompt(item: QuickPrompt) {
  input.value = item.prompt
  await sendMessage(item.scene)
}

async function sendMessage(scene: string = 'GUIDE', retryItem?: AiMessage) {
  const text = (retryItem?.requestText || input.value).trim()
  if (!text || sending.value) return
  if (!isLoggedIn()) {
    messages.value.push({
      id: newRequestId(),
      role: 'system',
      content: '请先登录极客账号后使用 AI 导购与个人订单查询服务。'
    })
    return
  }

  sending.value = true
  if (!retryItem) {
    messages.value.push({ id: newRequestId(), role: 'user', content: text })
    input.value = ''
  }

  const assistantMsg: AiMessage = retryItem ?? {
    id: newRequestId(),
    role: 'assistant',
    content: '',
    products: [],
    requestText: text
  }
  assistantMsg.error = undefined
  if (!retryItem) {
    messages.value.push(assistantMsg)
  }

  try {
    const convNo = await ensureConversation(scene)
    const reply = await mobileApi.request<{
      agent?: string
      content?: string
      tools?: Array<Record<string, unknown>>
      degraded?: boolean
    }>(`/api/v1/ai/conversations/${encodeURIComponent(convNo)}/messages`, {
      method: 'POST',
      body: { message: text, scene, requestId: newRequestId() }
    })
    assistantMsg.agent = reply.agent || 'GEEK AI'
    assistantMsg.content = reply.content || '已完成查询，可继续补充预算或场景条件。'
    assistantMsg.products = extractProducts(reply.tools)
    assistantMsg.degraded = Boolean(reply.degraded)
  } catch (e) {
    assistantMsg.error = e instanceof Error ? e.message : 'AI 助手暂时不可用，请重试'
    if (!assistantMsg.content) {
      assistantMsg.content = '本次请求未能完成，你可以点击重试或直接浏览首页精选与我的订单。'
    }
  } finally {
    sending.value = false
  }
}

function goProduct(id: number) {
  uni.navigateTo({ url: `/pages/product/product?spuId=${id}` })
}

function goOrders() {
  uni.navigateTo({ url: '/pages/orders/orders' })
}

function goAftersales() {
  uni.navigateTo({ url: '/pages/aftersales/aftersales' })
}

function goHome() {
  uni.switchTab({ url: '/pages/index/index' })
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

function onInputFocus(e: unknown) {
  keyboardFocused.value = true
  scrollFocusedIntoView(e)
}

function onInputBlur() {
  keyboardFocused.value = false
}
</script>

<template>
  <view class="page ai-page">
    <view class="hero-card">
      <text class="kicker">GEEK AI · MOBILE</text>
      <text class="title">参数对比与订单助手</text>
      <text class="desc">直接在手机端对比多品牌配置、预算选购，并解释你的订单状态与售后规则。</text>
      <view class="quick-links">
        <text class="quick-nav" @click="goOrders">我的订单</text>
        <text class="quick-nav" @click="goAftersales">售后服务</text>
        <text class="quick-nav" @click="goHome">首页精选</text>
      </view>
    </view>

    <view v-if="!isLoggedIn()" class="card login-hint">
      <text class="muted">登录后即可在手机端发起 AI 对话并关联本人订单数据。</text>
      <view class="btn-primary brand" style="margin-top:16rpx;min-height:76rpx" @click="goLogin">去登录账号</view>
    </view>

    <view class="card prompt-card">
      <text class="section-title">快捷提问</text>
      <view class="prompt-chips">
        <view
          v-for="item in QUICK_PROMPTS"
          :key="item.label"
          class="prompt-chip"
          @click="sendPrompt(item)"
        >
          {{ item.label }}
        </view>
      </view>
    </view>

    <view class="messages">
      <view v-for="msg in messages" :key="msg.id" class="msg-card" :class="msg.role">
        <view class="msg-head">
          <text class="msg-role">
            {{ msg.role === 'user' ? '我' : msg.role === 'assistant' ? (msg.agent || 'GEEK AI') : '能力说明' }}
          </text>
          <text v-if="msg.degraded" class="degraded-tag">已降级回复</text>
        </view>
        <text class="msg-body">{{ msg.content || (sending ? '正在结合商品库与订单上下文生成建议…' : '') }}</text>

        <view v-if="msg.error" class="msg-error">
          <text class="warn">{{ msg.error }}</text>
          <text class="retry-link" @click="sendMessage('GUIDE', msg)">重试发送</text>
        </view>

        <scroll-view v-if="msg.products?.length" scroll-x class="product-rail" :show-scrollbar="false">
          <view v-for="p in msg.products" :key="p.id" class="product-mini" @click="goProduct(p.id)">
            <image :src="p.coverUrl" mode="aspectFill" />
            <text class="mini-title">{{ p.title }}</text>
            <text v-if="p.minPrice != null" class="mini-price">{{ formatCny(p.minPrice) }}</text>
          </view>
        </scroll-view>
      </view>

      <view v-if="!hasUserMessages" class="empty-tip">
        <text class="muted">点上方快捷提问，或在下方输入你的预算与用途（如“5000 元轻薄本”）</text>
      </view>
    </view>

    <view class="composer" :class="{ 'keyboard-safe-static': keyboardFocused }">
      <input
        v-model="input"
        class="composer-input"
        placeholder="输入预算、场景或订单问题…"
        confirm-type="send"
        @focus="onInputFocus"
        @blur="onInputBlur"
        @confirm="sendMessage('GUIDE')"
      />
      <button
        class="composer-send" :disabled="sending || !input.trim()"
        :class="{ disabled: sending || !input.trim() }"
        @click="sendMessage('GUIDE')"
      >
        {{ sending ? '思考中' : '发送' }}
      </button>
    </view>
  </view>
</template>

<style scoped>
.ai-page {
  padding-top: 8rpx;
  padding-bottom: calc(156rpx + env(safe-area-inset-bottom));
  overflow-x: hidden;
}
.hero-card {
  margin: 16rpx 24rpx;
  padding: 30rpx 28rpx;
  border-radius: 26rpx;
  background: linear-gradient(145deg, #1b1e21, #323842);
  color: #fff;
}
.kicker { display: block; font-size: 20rpx; letter-spacing: 0.12em; opacity: 0.72; }
.title { display: block; margin-top: 10rpx; font-size: 36rpx; font-weight: 800; line-height: 1.3; }
.desc { display: block; margin-top: 10rpx; font-size: 24rpx; line-height: 1.55; opacity: 0.86; }
.quick-links { display: flex; flex-wrap: wrap; gap: 12rpx; margin-top: 20rpx; }
.quick-nav {
  padding: 8rpx 20rpx; border-radius: 999rpx; background: rgba(255, 255, 255, 0.14);
  color: #fff; font-size: 22rpx; font-weight: 600;
}
.login-hint { display: flex; flex-direction: column; }
.prompt-card { padding: 22rpx 24rpx; }
.section-title { display: block; font-size: 26rpx; font-weight: 700; margin-bottom: 14rpx; }
.prompt-chips { display: flex; flex-wrap: wrap; gap: 12rpx; }
.prompt-chip {
  padding: 10rpx 20rpx; border-radius: 999rpx; background: #f3f5f7;
  color: #17191c; font-size: 24rpx; font-weight: 500;
}
.messages { padding: 0 24rpx; display: flex; flex-direction: column; gap: 16rpx; }
.msg-card {
  padding: 22rpx 24rpx; border-radius: 20rpx; background: #fff;
  box-shadow: 0 6rpx 20rpx rgba(23, 25, 28, 0.04);
}
.msg-card.user { background: #fff7ed; border: 1rpx solid #fed7aa; }
.msg-card.system { background: #f8fafc; border: 1rpx solid #e2e8f0; }
.msg-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8rpx; }
.msg-role { font-size: 22rpx; font-weight: 700; color: #64748b; }
.degraded-tag { font-size: 20rpx; color: #b45309; background: #fef3c7; padding: 2rpx 10rpx; border-radius: 999rpx; }
.msg-body { display: block; font-size: 26rpx; line-height: 1.55; color: #17191c; word-break: break-word; }
.msg-error { display: flex; align-items: center; justify-content: space-between; gap: 12rpx; margin-top: 12rpx; }
.retry-link { font-size: 24rpx; color: #ff6a2b; font-weight: 700; flex-shrink: 0; }
.product-rail { white-space: nowrap; margin-top: 16rpx; }
.product-mini {
  display: inline-flex; flex-direction: column; width: 210rpx; margin-right: 14rpx;
  padding: 12rpx; border-radius: 14rpx; background: #f8fafc; vertical-align: top;
}
.product-mini image { width: 186rpx; height: 186rpx; border-radius: 10rpx; background: #e8ebef; }
.mini-title {
  margin-top: 8rpx; font-size: 22rpx; font-weight: 600; color: #17191c;
  white-space: normal; line-height: 1.35; max-height: 60rpx; overflow: hidden;
}
.mini-price { margin-top: 6rpx; font-size: 24rpx; font-weight: 750; color: #ff6a2b; }
.empty-tip { padding: 12rpx 8rpx; text-align: center; }
.composer {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 12rpx;
  padding: 14rpx 20rpx calc(14rpx + env(safe-area-inset-bottom));
  background: rgba(255, 255, 255, 0.98);
  border-top: 1px solid #eef1f3;
  box-shadow: 0 -8rpx 24rpx rgba(23, 25, 28, 0.05);
  box-sizing: border-box;
}
.composer.keyboard-safe-static {
  position: static;
  margin: 20rpx 24rpx 0;
  border-radius: 20rpx;
  border-top: 0;
}
.composer-input {
  flex: 1; min-width: 0; min-height: 76rpx; padding: 0 22rpx;
  background: #f3f5f7; border-radius: 999rpx; font-size: 26rpx;
}
.composer-send {
  padding: 0 28rpx; min-height: 76rpx; border-radius: 999rpx;
  background: #ff6a2b; color: #fff; font-size: 26rpx; font-weight: 700;
  display: flex; align-items: center; justify-content: center; flex-shrink: 0;
}
.composer-send.disabled { opacity: 0.45; }
</style>
