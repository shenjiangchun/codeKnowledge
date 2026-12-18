import type { TeamIssue } from '@/api/issue'
import { isTaskActive, type TaskLike } from '@/api/taskStatus'

/**
 * 首页「我的工作」的汇总（v7 试用 P40：多项目的人首页只看得到当前项目）。
 * 纯函数：HomeView 负责把各项目的 issue 取回来，这里负责挑出「我的」并跨项目排序。
 */

/** 「我负责的」：指派给我，或者还没指派时我是创建人。比的是用户名。 */
export function isMyIssue(i: Pick<TeamIssue, 'assigneeId' | 'assigneeName' | 'reporter'>, username: string | null): boolean {
  if (!username) return false
  if (i.assigneeId != null) return i.assigneeName === username
  return i.reporter === username
}

export interface ProjectIssues {
  projectId: string
  projectName: string
  issues: TeamIssue[]
}

export type MyIssue = TeamIssue & { projectName: string }

const RANK: Record<string, number> = { urgent: 0, high: 1, medium: 2, low: 3 }

/**
 * 我负责的、还没完成的 issue，跨项目汇总：紧急的在前，其次按更新时间新的在前。
 * 同一条 issue 只算一次（项目清单重复时）。
 */
export function summarizeMyOpenIssues(groups: ProjectIssues[], username: string | null, limit = 8): MyIssue[] {
  const seen = new Set<string>()
  const out: MyIssue[] = []
  for (const g of groups) {
    for (const i of g.issues) {
      const key = `${i.projectId}:${i.id}`
      if (seen.has(key) || i.status === 'done' || !isMyIssue(i, username)) continue
      seen.add(key)
      out.push({ ...i, projectName: g.projectName })
    }
  }
  return out
    .sort((a, b) =>
      (RANK[a.priority] ?? 9) - (RANK[b.priority] ?? 9)
      || Number(b.updatedAt ?? 0) - Number(a.updatedAt ?? 0))
    .slice(0, limit)
}

/** 各项目里我负责的未完成数：{ projectId: 条数 } */
export function countMyOpenByProject(groups: ProjectIssues[], username: string | null): Record<string, number> {
  const out: Record<string, number> = {}
  for (const g of groups) {
    const n = g.issues.filter(i => i.status !== 'done' && isMyIssue(i, username)).length
    if (n) out[g.projectId] = n
  }
  return out
}

/** 还没结束的任务（排队中 / 运行中）：运行中的在前，其余按创建时间新的在前。 */
export function activeTasks<T extends TaskLike & { createdAt?: string | number | null }>(tasks: T[], limit = 8): T[] {
  return tasks
    .filter(t => isTaskActive(t.status))
    .sort((a, b) =>
      Number(String(b.status).toLowerCase() === 'running') - Number(String(a.status).toLowerCase() === 'running')
      || Number(b.createdAt ?? 0) - Number(a.createdAt ?? 0))
    .slice(0, limit)
}
