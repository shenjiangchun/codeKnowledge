import request from '@/utils/request'

/** 待确认中心 / 运行托盘的统一条目（后端 /api/center）。 */
export interface CenterItem {
  kind: 'fix-run' | 'ram-demand' | 'ram-demand-clarify' | 'ram-demand-hitl' | 'merge' | 'phase2' | 'kg-task' | 'vector-task' | 'log-report' | 'team-task' | 'gate' | 'tool-approval' | 'plan'
  id: string
  title: string
  status: string
  progress: Record<string, unknown> | null
  projectPath: string | null
  startedAt: number | null
  updatedAt: number | null
  url: string | null
  /** 有 issue 语义的条目（人工门）：点击落地打开这条 issue 详情。 */
  issueId: number | null
}

export function pendingItems(): Promise<CenterItem[]> {
  return request.get('/center/pending')
}

export function runningItems(): Promise<CenterItem[]> {
  return request.get('/center/running')
}
