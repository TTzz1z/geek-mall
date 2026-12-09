<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { newUuid } from '@geek-mall/shared-utils'
import { mallApi, mallApiBase } from '../api'

type Message = { messageId: string | number; senderType: string; content: string; sentAt?: string }
type Ticket = { ticket: string; wsPath: string }
const sessionNo = ref('')
const phase = ref<'idle' | 'connecting' | 'online' | 'reconnecting' | 'closed'>('idle')
const draft = ref('')
const error = ref('')
const sending = ref(false)
const messages = ref(new Map<string, Message>())
const history = computed(() => [...messages.value.values()].sort((a, b) => {
  const time = String(a.sentAt || '').localeCompare(String(b.sentAt || ''))
  return time || String(a.messageId).localeCompare(String(b.messageId), 'en', { numeric: true })
}))
let socket: WebSocket | undefined
let retryTimer: ReturnType<typeof setTimeout> | undefined
let retries = 0
let generation = 0
let cursor: string | undefined
let caughtUp = false
let openKey = newUuid()
let pending: { content: string; key: string } | undefined

function path(no: string) {
  return `/api/v1/service/sessions/${encodeURIComponent(no)}/messages`
}

function append(message: Message) {
  if (message.messageId == null || typeof message.content !== 'string') return
  messages.value.set(String(message.messageId), message)
}

async function catchUp(no: string, attempt: number) {
  const after = cursor ? `?afterMessageId=${encodeURIComponent(cursor)}` : ''
  const rows = await mallApi.request<Message[]>(path(no) + after)
  if (attempt !== generation) return
  for (const message of rows) {
    append(message)
    if (message.messageId != null) cursor = String(message.messageId)
  }
}

function reconnect(attempt: number) {
  if (attempt !== generation || retryTimer) return
  caughtUp = false
  phase.value = 'reconnecting'
  retryTimer = setTimeout(() => {
    retryTimer = undefined
    void connect(attempt)
  }, Math.min(1_000 * 2 ** retries++, 15_000))
}

async function connect(attempt: number) {
  const no = sessionNo.value
  if (attempt !== generation || !no) return
  try {
    const ticket = await mallApi.request<Ticket>('/api/v1/service/ws-ticket', {
      method: 'POST', body: JSON.stringify({ sessionNo: no })
    })
    if (attempt !== generation) return
    if (ticket.wsPath !== '/ws/service/chat' || !ticket.ticket) throw new Error('实时连接地址无效')
    const url = new URL(ticket.wsPath, new URL(mallApiBase || '/', window.location.href))
    url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
    url.searchParams.set('ticket', ticket.ticket)
    const connection = new WebSocket(url)
    socket = connection
    connection.onmessage = event => {
      if (attempt !== generation || socket !== connection) return
      try {
        const envelope = JSON.parse(event.data) as { type: string; sessionNo: string; message?: Message }
        if (envelope.type !== 'MESSAGE' || envelope.sessionNo !== no || !envelope.message) return
        append(envelope.message)
        if (caughtUp && envelope.message.messageId != null) cursor = String(envelope.message.messageId)
      } catch { /* ignore malformed frames */ }
    }
    connection.onopen = async () => {
      try {
        await catchUp(no, attempt)
        if (attempt !== generation || socket !== connection || connection.readyState !== WebSocket.OPEN) return
        caughtUp = true
        phase.value = 'online'
        error.value = ''
        retries = 0
      } catch {
        connection.close()
      }
    }
    connection.onclose = () => {
      if (socket !== connection) return
      socket = undefined
      reconnect(attempt)
    }
  } catch (reason) {
    if (attempt !== generation) return
    error.value = reason instanceof Error ? reason.message : '实时连接暂不可用'
    reconnect(attempt)
  }
}

async function start() {
  phase.value = 'connecting'
  error.value = ''
  const attempt = ++generation
  try {
    const opened = await mallApi.request<{ sessionNo: string; status: string }>('/api/v1/service/sessions', {
      method: 'POST', headers: { 'X-Idempotency-Key': openKey }, body: '{}'
    })
    if (attempt !== generation) return
    sessionNo.value = opened.sessionNo
    if (opened.status === 'CLOSED') {
      phase.value = 'closed'
      openKey = newUuid()
      await catchUp(opened.sessionNo, attempt)
      return
    }
    void connect(attempt)
  } catch (reason) {
    if (attempt !== generation) return
    phase.value = 'idle'
    error.value = reason instanceof Error ? reason.message : '无法发起客服会话'
  }
}

async function send() {
  const content = draft.value.trim()
  const no = sessionNo.value
  if (!content || sending.value || !no || phase.value === 'closed') return
  if (pending?.content !== content) pending = { content, key: newUuid() }
  const attempt = generation
  sending.value = true
  error.value = ''
  try {
    const response = await mallApi.request<{ messageId: string | number }>(path(no), {
      method: 'POST',
      headers: { 'X-Idempotency-Key': pending.key },
      body: JSON.stringify({ content })
    })
    if (attempt !== generation) return
    // The committed message body comes from history/live delivery. Recover it when offline.
    if (!caughtUp || !messages.value.has(String(response.messageId))) await catchUp(no, attempt)
    if (draft.value.trim() === content) draft.value = ''
    pending = undefined
  } catch (reason) {
    if (attempt === generation) error.value = reason instanceof Error ? reason.message : '发送失败，请重试'
  } finally {
    if (attempt === generation) sending.value = false
  }
}

onBeforeUnmount(() => {
  generation++
  clearTimeout(retryTimer)
  socket?.close()
})
</script>

<template>
  <section class="panel-block service-chat" data-testid="service-chat" aria-labelledby="service-chat-title">
    <h2 id="service-chat-title">在线客服</h2>
    <button v-if="!sessionNo" type="button" class="account-cta" :disabled="phase === 'connecting'" @click="start">
      {{ phase === 'connecting' ? '正在接入…' : '开始客服会话' }}
    </button>
    <template v-else>
      <p role="status">{{ phase === 'online' ? '已连接' : phase === 'closed' ? '会话已结束' : '正在连接实时消息…' }} · {{ sessionNo }}</p>
      <ol class="service-chat-history" aria-label="会话消息">
        <li v-for="message in history" :key="message.messageId" data-testid="service-message" :data-message-id="message.messageId">
          <small>{{ message.senderType === 'USER' ? '买家' : message.senderType === 'AGENT' ? '客服' : '系统' }}</small>
          <p>{{ message.content }}</p>
        </li>
      </ol>
      <form v-if="phase !== 'closed'" class="user-form account-form" @submit.prevent="send">
        <label>客服消息<input v-model="draft" maxlength="2000" required /></label>
        <button type="submit" :disabled="sending || !draft.trim()">发送消息</button>
      </form>
    </template>
    <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
  </section>
</template>
