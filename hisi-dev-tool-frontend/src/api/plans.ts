// 计划审批（Piora 内核借鉴 E1/E2/P4）：模型提交的可审计划，管理员批准/驳回（驳回必带理由）。
import request from '@/utils/request'

export interface PlanItem {
  id: number
  sessionId: string
  flow: string
  version: number
  planMd: string
  stepsJson: string | null
  goalJson: string | null
  createdAt: number
}

export interface PendingPlans {
  items: PlanItem[]
}

export function listPendingPlans(): Promise<PendingPlans> {
  return request.get('/team/plans')
}

export function approvePlan(id: number): Promise<unknown> {
  return request.post(`/team/plans/${id}/approve`)
}

export function denyPlan(id: number, reason: string): Promise<unknown> {
  return request.post(`/team/plans/${id}/deny`, { reason })
}
