import type { IssueRelation } from '@/api/issue'

/**
 * Issue 之间的阻塞关系（v7 试用 P30：被阻塞的 Issue 以前可以照常流转，不拦也不提醒）。
 * 「阻塞于」= kind 为 blocked_by 的依赖，目标是还没完成（status ≠ done）的 Issue。
 */
export const DONE = 'done'

/** 还没完成的前置阻塞项。 */
export function openBlockers(relations: IssueRelation[]): IssueRelation[] {
  return relations.filter(r => r.kind === 'blocked_by' && r.toStatus !== DONE)
}

/** 往「往前走」的方向流转（进行中 / 待验收 / 已完成）时才需要提醒；退回待办、待规划不用。 */
export function needsBlockConfirm(targetStatus: string): boolean {
  return targetStatus === 'in_progress' || targetStatus === 'in_review' || targetStatus === DONE
}

function statusName(status: string | undefined | null): string {
  const names: Record<string, string> = {
    backlog: '待规划', todo: '待办', in_progress: '进行中', in_review: '评审中', done: '已完成',
  }
  return names[status ?? ''] ?? (status || '未知')
}

/** 弹确认框时列出的阻塞项：「#3 登录改造（进行中）、#5 权限模型（待办）」。 */
export function blockerSummary(relations: IssueRelation[], limit = 5): string {
  const lines = relations.slice(0, limit).map(r => {
    const title = (r.toTitle ?? '').trim() || '（无标题）'
    return `#${r.toIdentifier ?? r.toId} ${title}（${statusName(r.toStatus)}）`
  })
  if (relations.length > limit) lines.push(`等 ${relations.length} 项`)
  return lines.join('、')
}

export interface BlockConfirmCopy {
  /** 标题 */
  title: string
  /** 正文 */
  body: string
}

export function blockConfirmCopy(targetStatus: string, relations: IssueRelation[]): BlockConfirmCopy {
  return {
    title: `还有 ${relations.length} 个前置阻塞没完成`,
    body: `这条 Issue 还被下面的 Issue 阻塞，它们还没完成：\n${blockerSummary(relations)}\n\n仍要流转到「${statusName(targetStatus)}」吗？`,
  }
}

// ── 列表 / 看板卡片上的关系标记（P30：看板看不出谁被谁阻塞）──

/** 指向某条 Issue 的依赖（别的 Issue 的 blocked_by 指向它） */
export interface IncomingRelation {
  fromId: number | string
  kind: string
}

/**
 * 反向索引：toId → 指向它的依赖。
 * relations 接口只给「这条 Issue 的依赖」（from 侧），要知道「我阻塞了谁」得把所有 Issue 的依赖翻一遍。
 */
export function incomingRelations(relationsByIssue: Map<string, IssueRelation[]>): Map<string, IncomingRelation[]> {
  const out = new Map<string, IncomingRelation[]>()
  for (const rels of relationsByIssue.values()) {
    for (const r of rels) {
      const key = String(r.toId)
      const list = out.get(key) ?? []
      list.push({ fromId: r.fromId, kind: r.kind })
      out.set(key, list)
    }
  }
  return out
}

export interface RelationBadge {
  /** 还没完成的前置阻塞项：这条 Issue 被谁阻塞 */
  blockedBy: IssueRelation[]
  /** 这条 Issue 阻塞了谁（对方还没完成） */
  blocking: Array<{ id: number | string; title: string; status: string; identifier?: number | string }>
  /** 父任务的 id（没有就是 null） */
  parentId: number | string | null
}

/**
 * 卡片 / 列表行上要标出来的关系。
 * issueOf：按 id 找 Issue（标题、状态、序号从已加载的列表里拿）。
 */
export function relationBadges(
  issue: { id: number | string; parentId?: number | string | null },
  relations: IssueRelation[],
  incoming: IncomingRelation[],
  issueOf: (id: number | string) => { id: number | string; title: string; status: string; identifier?: number | string } | undefined,
): RelationBadge {
  const blockedBy = openBlockers(relations)
  const blocking: RelationBadge['blocking'] = []
  for (const inc of incoming) {
    if (inc.kind !== 'blocked_by') continue
    const other = issueOf(inc.fromId)
    if (other && other.status !== DONE) {
      blocking.push({ id: other.id, title: other.title, status: other.status, identifier: other.identifier })
    }
  }
  return { blockedBy, blocking, parentId: issue.parentId ?? null }
}

function joinRefs(refs: string[], total: number): string {
  return `${refs.slice(0, 3).join('、')}${total > 3 ? ` 等 ${total} 项` : ''}`
}

/** 卡片上的两行小字：「被 #3、#5 阻塞」「阻塞 #8」；没有关系时是空串 */
export function badgeText(b: RelationBadge): { blocked: string; blocking: string } {
  const blockedRefs = b.blockedBy.map(r => `#${r.toIdentifier ?? r.toId}`)
  const blockingRefs = b.blocking.map(x => `#${x.identifier ?? x.id}`)
  return {
    blocked: b.blockedBy.length ? `被 ${joinRefs(blockedRefs, b.blockedBy.length)} 阻塞` : '',
    blocking: b.blocking.length ? `阻塞 ${joinRefs(blockingRefs, b.blocking.length)}` : '',
  }
}
