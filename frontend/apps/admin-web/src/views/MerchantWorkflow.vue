<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { aftersaleTimeline, formatDateTime, newUuid } from '@geek-mall/shared-utils'
import { adminApi } from '../api'

type Action = 'INSPECT_ACCEPT' | 'INSPECT_REJECT' | 'REPAIR_SUCCEEDED' | 'REPAIR_UNREPAIRABLE' | 'SHIP_OUTBOUND'
interface Detail {
  aftersaleNo: string
  workflowStage?: string
  workflowReason?: string
  outboundPending?: boolean
  outboundTrackingNo?: string
  outboundCarrierCode?: string
  logs?: Array<{ workflowStage?: string; toWorkflowStage?: string; createdAt?: string; reason?: string }>
}
const props = defineProps<{ detail: Detail }>()
const emit = defineEmits<{ updated: [Record<string, unknown>] }>()
const timeline = computed(() => aftersaleTimeline(props.detail))
const stageActions: Readonly<Record<string, Action[]>> = {
  RECEIVED: ['INSPECT_ACCEPT', 'INSPECT_REJECT'],
  REPAIR_IN_PROGRESS: ['REPAIR_SUCCEEDED', 'REPAIR_UNREPAIRABLE'],
  REPLACEMENT_READY: ['SHIP_OUTBOUND'],
  REPAIR_READY: ['SHIP_OUTBOUND'],
  RETURN_ORIGINAL_READY: ['SHIP_OUTBOUND']
}
const labels: Record<Action, string> = {
  INSPECT_ACCEPT: '验收通过', INSPECT_REJECT: '拒绝验收',
  REPAIR_SUCCEEDED: '维修完成', REPAIR_UNREPAIRABLE: '无法维修', SHIP_OUTBOUND: '登记售后发货'
}
const actions = computed(() => props.detail.outboundPending ? [] : (stageActions[props.detail.workflowStage || ''] || []))
const action = ref<Action | ''>('')
const reason = ref('')
const carrierCode = ref('')
const trackingNo = ref('')
const busy = ref(false)
const error = ref('')
const requiresReason = computed(() => action.value === 'INSPECT_REJECT' || action.value === 'REPAIR_UNREPAIRABLE')
let pending: { signature: string; key: string } | undefined

watch(() => props.detail.workflowStage, () => {
  action.value = ''
  reason.value = ''
  carrierCode.value = ''
  trackingNo.value = ''
})

async function submit() {
  if (busy.value || !action.value || !actions.value.includes(action.value)) return
  if (requiresReason.value && !reason.value.trim()) return
  if (action.value === 'SHIP_OUTBOUND' && (!carrierCode.value.trim() || !trackingNo.value.trim())) return
  const body = {
    action: action.value,
    ...(requiresReason.value ? { reason: reason.value.trim() } : {}),
    ...(action.value === 'SHIP_OUTBOUND' ? { carrierCode: carrierCode.value.trim(), trackingNo: trackingNo.value.trim() } : {})
  }
  const signature = JSON.stringify(body)
  if (pending?.signature !== signature) pending = { signature, key: newUuid() }
  busy.value = true
  error.value = ''
  try {
    const updated = await adminApi.request<Record<string, unknown>>(
      `/api/v1/merchant/aftersales/${encodeURIComponent(props.detail.aftersaleNo)}/workflow-actions`,
      { method: 'POST', headers: { 'X-Idempotency-Key': pending.key }, body: signature }
    )
    pending = undefined
    action.value = ''
    emit('updated', updated)
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '售后操作失败'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="workflow-panel" data-testid="aftersale-timeline" aria-label="售后进度">
    <ol class="case-timeline">
      <li v-for="(step, index) in timeline" :key="index" :aria-current="index === timeline.length - 1 ? 'step' : undefined">
        {{ step.label }} <small v-if="step.at">{{ formatDateTime(step.at) }}</small>
        <p v-if="step.reason">{{ step.reason }}</p>
      </li>
    </ol>
    <p v-if="detail.workflowReason">{{ detail.workflowReason }}</p>
    <p v-if="detail.outboundTrackingNo">{{ detail.outboundCarrierCode }} {{ detail.outboundTrackingNo }}</p>
    <p v-if="detail.outboundPending" role="status">已登记发货，等待仓库处理。</p>
    <form v-if="actions.length" class="workspace-controls" @submit.prevent="submit">
      <label>处理方式
        <select v-model="action" class="workspace-control" required :disabled="busy">
          <option value="">选择操作</option>
          <option v-for="option in actions" :key="option" :value="option">{{ labels[option] }}</option>
        </select>
      </label>
      <label v-if="requiresReason">原因<input v-model="reason" class="workspace-control" required :disabled="busy" /></label>
      <template v-if="action === 'SHIP_OUTBOUND'">
        <label>承运商代码<input v-model="carrierCode" class="workspace-control" required :disabled="busy" /></label>
        <label>物流单号<input v-model="trackingNo" class="workspace-control" required :disabled="busy" /></label>
      </template>
      <button type="submit" class="workspace-control" :disabled="busy || !action">提交处理</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>
