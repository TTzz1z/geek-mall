const workflowLabels: Readonly<Record<string, string>> = {
  AWAITING_RETURN: '等待回寄',
  IN_TRANSIT: '回寄运输中',
  RECEIVED: '已签收，等待验收',
  REPLACEMENT_PENDING: '等待换货库存',
  REPLACEMENT_READY: '换货待发出',
  REPAIR_IN_PROGRESS: '维修中',
  REPAIR_READY: '维修完成，待发出',
  RETURN_ORIGINAL_READY: '原商品待退回',
  OUTBOUND_SHIPPED: '已寄出，等待买家确认',
  COMPLETED: '已完成',
  LEGACY_PENDING: '历史售后待处理'
}

type WorkflowLog = { workflowStage?: string; toWorkflowStage?: string; toStatus?: string; createdAt?: string; reason?: string }
export function aftersaleTimeline(detail: { workflowStage?: string; logs?: WorkflowLog[] }) {
  if (!detail.workflowStage) return []
  const stages = (detail.logs ?? []).flatMap(log => {
    const stage = log.toWorkflowStage || log.workflowStage || (log.toStatus && workflowLabels[log.toStatus] ? log.toStatus : undefined)
    return stage ? [{ stage, label: workflowLabels[stage] || stage, at: log.createdAt, reason: log.reason }] : []
  })
  const stage = detail.workflowStage
  if (stage && stages.at(-1)?.stage !== stage) {
    stages.push({ stage, label: workflowLabels[stage] || stage, at: undefined, reason: undefined })
  }
  return stages
}

export function invoiceStatusLabel(status: string): string {
  const labels: Readonly<Record<string, string>> = {
    REQUESTED: '待开具', ISSUED: '已开具', ADJUSTED: '已调整', VOIDED: '已作废', FAILED: '开具失败'
  }
  return labels[status] || status
}
