import type { InboxItem } from '@/api/inbox'

/**
 * 收件箱的条目整理（v7 试用 S4：同一条评论显示成两行）。
 * 后端已经做了 60 秒去重；这里再按「类型 + 对象 + 正文」兜一道底，
 * 旧数据里重复的行也不会并排出现（保留最新的那条）。
 */
export function dedupeInboxItems<T extends Pick<InboxItem, 'id' | 'type' | 'issueId' | 'taskId' | 'body'>>(items: T[]): T[] {
  const latest = new Map<string, T>()
  for (const it of items) {
    const key = `${it.type}|${it.issueId ?? ''}|${it.taskId ?? ''}|${it.body.trim()}`
    const prev = latest.get(key)
    if (!prev || Number(it.id) > Number(prev.id)) latest.set(key, it)
  }
  // 保持接口给的顺序（新的在前），只去掉被更新的那条顶替的
  const keep = new Set(latest.values())
  return items.filter(it => keep.has(it))
}

/** 通知的标签和颜色；没有登记的类型原样显示类型码 */
export const INBOX_TYPES: Record<string, { label: string; tag: 'danger' | 'warning' | 'info' | 'success' }> = {
  DECISION_PENDING: { label: '待我决策', tag: 'warning' },
  ASSIGNED: { label: '指派给我', tag: 'info' },
  RUN_FAILED: { label: '运行失败', tag: 'danger' },
  MR_PENDING: { label: 'MR 待评审', tag: 'success' },
  MENTION: { label: '@提及', tag: 'info' },
  // 后端有这一类（席位快满时发给管理员），以前没配标签，页面上直接显示英文常量
  SEAT_WARNING: { label: '席位预警', tag: 'warning' },
  // 申请建团队项目 / 申请加入项目（发给负责人、管理员）
  PROJECT_REQUEST: { label: '项目申请', tag: 'warning' },
  JOIN_APPROVED: { label: '加入项目已通过', tag: 'success' },
  JOIN_REJECTED: { label: '加入项目未通过', tag: 'danger' },
}

/** 点一条通知去哪里：没有 issue / task 的类型给出站内路径；返回 null 表示没有可跳转的对象 */
export function inboxTarget(item: Pick<InboxItem, 'type' | 'issueId' | 'taskId'>): string | null {
  if (item.issueId) return '/team/issues'
  if (item.taskId) return '/team/sessions'
  if (item.type === 'SEAT_WARNING') return '/team/seats'
  // 建项目的申请：管理员去审批，申请人去看自己的申请和结果（同一个页面，按身份显示不同的内容）
  if (item.type === 'PROJECT_REQUEST') return '/admin/projects?tab=requests'
  return null
}

/**
 * 通知正文开头的那个词：多数通知是「某某 在评论中 @了你：…」「某某 申请建团队项目「…」」，
 * 开头是发通知的人的用户名。把它换成人看得懂的姓名。
 */
export function inboxBodyLead(body: string): string {
  const m = /^(\S{1,64})(?=\s|$)/.exec(body ?? '')
  return m ? m[1] : ''
}

/** 把正文开头的用户名换成姓名（nameOf 查不到时原样返回，正文不变） */
export function inboxBodyWithName(body: string, nameOf: (username: string) => string): string {
  const lead = inboxBodyLead(body)
  if (!lead) return body
  const shown = nameOf(lead)
  return shown === lead ? body : shown + body.slice(lead.length)
}
