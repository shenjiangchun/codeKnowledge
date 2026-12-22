// 工具审批（Piora 内核借鉴 P1/P4）：ask/review 门禁模式拦下的写/执行类工具调用，管理员在这里批。
// 批准按「工具+参数指纹」生效——同一工具换一组参数就是另一张审批单。
import request from '@/utils/request'

export interface ToolApprovalItem {
  id: number
  sessionId: string
  tool: string
  fingerprint: string
  createdAt: number
}

export interface PendingApprovals {
  items: ToolApprovalItem[]
}

export function listPendingToolApprovals(): Promise<PendingApprovals> {
  return request.get('/team/tool-approvals')
}

export function approveToolApproval(id: number): Promise<unknown> {
  return request.post(`/team/tool-approvals/${id}/approve`)
}

export function denyToolApproval(id: number): Promise<unknown> {
  return request.post(`/team/tool-approvals/${id}/deny`)
}
