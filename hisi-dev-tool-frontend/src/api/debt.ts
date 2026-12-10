import request from '@/utils/request'
import type { TeamIssue } from '@/api/issue'

export interface DebtKpi {
  total: number | string
  open: number | string
  running: number | string
  done: number | string
  cleared7d: number | string
  p0: number | string
  p1: number | string
  p2: number | string
  byProject: { projectId: string; name: string; total?: number | string; done?: number | string; open?: number | string }[]
}

export const debtApi = {
  kpi(): Promise<DebtKpi> {
    return request.get('/team/debt/kpi')
  },

  board(filters?: { status?: string; source?: string; severity?: string; projectId?: string }): Promise<TeamIssue[]> {
    const params: Record<string, string> = {}
    if (filters?.status) params.status = filters.status
    if (filters?.source) params.source = filters.source
    if (filters?.severity) params.severity = filters.severity
    if (filters?.projectId) params.projectId = filters.projectId
    return request.get('/team/debt/board', { params })
  }
}
