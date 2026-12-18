import type { IssueEvent } from '@/api/issue'

/**
 * Issue 相关的文案与格式化（v7 试用 S4：时间线中英混排、创建者一列裸露 UUID；评论里的 #12 不是链接）。
 * 纯函数，列表、看板、抽屉、首页共用一份。
 */

export const ISSUE_STATUSES: { value: string; label: string }[] = [
  { value: 'backlog', label: '待规划' },
  { value: 'todo', label: '待办' },
  { value: 'in_progress', label: '进行中' },
  { value: 'in_review', label: '评审中' },
  { value: 'done', label: '已完成' },
]

export const ISSUE_PRIORITIES: { value: string; label: string }[] = [
  { value: 'low', label: '低' }, { value: 'medium', label: '中' }, { value: 'high', label: '高' }, { value: 'urgent', label: '紧急' },
]

/** Issue 类型：issueRepository.create 写入的是 task；技术债看板迁移过来的是 debt。 */
export const ISSUE_TYPES: Record<string, string> = {
  task: '任务',
  debt: '技术债',
  bug: '缺陷',
}

export function statusLabel(status: string | null | undefined): string {
  return ISSUE_STATUSES.find(s => s.value === status)?.label ?? (status || '')
}

export function priorityLabel(priority: string | null | undefined): string {
  return ISSUE_PRIORITIES.find(p => p.value === priority)?.label ?? (priority || '')
}

export function typeLabel(type: string | null | undefined): string {
  return ISSUE_TYPES[type ?? ''] ?? (type || '任务')
}

export function statusTagType(status: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
    done: 'success', in_progress: 'primary', in_review: 'warning', backlog: 'info', todo: 'danger',
  }
  return map[status ?? ''] ?? 'info'
}

export function priorityTagType(priority: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info'> = {
    urgent: 'danger', high: 'warning', medium: 'info', low: 'success',
  }
  return map[priority ?? ''] ?? 'info'
}

export function typeTagType(type: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info'> = {
    task: 'info', debt: 'warning', bug: 'danger',
  }
  return map[type ?? ''] ?? 'info'
}

/** 「#12 标题」 */
export function issueRefTitle(i: { identifier: number | string; title: string }): string {
  return `#${i.identifier} ${i.title}`
}

// ── 评论里的 #12 → 可点的链接 ──

export type IssueRefPart =
  | { type: 'text'; text: string }
  | { type: 'issue'; identifier: number }

// # 后面跟 1–9 位数字；前面一个字符不能是字母、数字、下划线（排除 C#5、abc#12 这类）
const ISSUE_REF = /#(\d{1,9})(?!\d)/g
const WORD_BEFORE = /[\w&]/

/** 把一段文字按「#序号」切开：文字部分原样输出，#序号部分交给界面渲染成跳转链接。 */
export function splitIssueRefs(text: string): IssueRefPart[] {
  const parts: IssueRefPart[] = []
  if (!text) return parts
  let cursor = 0
  ISSUE_REF.lastIndex = 0
  let m: RegExpExecArray | null
  while ((m = ISSUE_REF.exec(text)) !== null) {
    const before = m.index > 0 ? text[m.index - 1] : ''
    // 紧跟在上一个 #序号 后面的（#1#2）不算被字母数字挡住
    if (before && WORD_BEFORE.test(before) && m.index !== cursor) continue
    // 「@#12」里的 @ 是引用记号的一部分，不当成正文显示
    const lead = text.slice(cursor, m.index)
    const shown = lead.endsWith('@') ? lead.slice(0, -1) : lead
    if (shown) parts.push({ type: 'text', text: shown })
    parts.push({ type: 'issue', identifier: Number(m[1]) })
    cursor = m.index + m[0].length
  }
  if (cursor < text.length) parts.push({ type: 'text', text: text.slice(cursor) })
  return parts
}

// ── UUID 不再整串裸露 ──

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/** 是 UUID 就截短成前 8 位，不是（普通用户名）原样返回。 */
export function shortUuid(value: string | null | undefined, len = 8): string {
  const v = (value ?? '').trim()
  if (!v) return ''
  return UUID.test(v) ? `${v.slice(0, len)}…` : v
}

export interface DisplayName {
  text: string
  /** 完整值（截短时拿来放在 title 里）；没截短时为空串 */
  title: string
  truncated: boolean
}

/** 一列里显示的名字：有显示名就显示显示名；是 UUID 就截短，完整值放进提示。 */
export function displayName(name: string | null | undefined, fallback = '—'): DisplayName {
  const v = (name ?? '').trim()
  if (!v) return { text: fallback, title: '', truncated: false }
  if (!UUID.test(v)) return { text: v, title: '', truncated: false }
  return { text: `${v.slice(0, 8)}…`, title: v, truncated: true }
}

// ── 时间线 ──

/** 后端的 actor 在系统事件里可能是 null（依赖收齐、webhook），所以这里允许空 */
type EventLike = Pick<IssueEvent, 'kind' | 'fromValue' | 'toValue'> & { actor?: string | null }

function person(value: string, names: ReadonlyMap<string, string>): string {
  if (!value || value === 'null') return '未指派'
  return names.get(value) ?? `成员#${value}`
}

/**
 * 时间线一句话（全部中文，不再出现「todo → in_progress」「xx commented」）。
 * names：用户 id → 姓名（指派事件记的是用户 id）。
 */
export function issueEventText(e: EventLike, names: ReadonlyMap<string, string> = new Map()): string {
  const actor = e.actor?.trim() || '系统'
  const from = e.fromValue && e.fromValue !== 'null' ? e.fromValue : ''
  const to = e.toValue && e.toValue !== 'null' ? e.toValue : ''
  switch (e.kind) {
    case 'created':
      return `${actor} 创建了 Issue${to ? `（${statusLabel(to)}）` : ''}`
    case 'claimed':
      return `${actor} 认领了此 Issue，成为负责人`
    case 'commented':
      return `${actor} 发表了评论`
    case 'status':
      return from
        ? `${actor} 把状态从「${statusLabel(from)}」改为「${statusLabel(to)}」`
        : `${actor} 把状态改为「${statusLabel(to)}」`
    case 'assigned': {
      const was = person(from, names)
      const now = person(to, names)
      if (!from && to) return `${actor} 指派给 ${now}`
      if (from && !to) return `${actor} 取消了 ${was} 的指派`
      return `${actor} 把负责人从 ${was} 改为 ${now}`
    }
    case 'priority':
      return from
        ? `${actor} 把优先级从「${priorityLabel(from)}」改为「${priorityLabel(to)}」`
        : `${actor} 把优先级设为「${priorityLabel(to)}」`
    case 'labeled':
      return from ? `${actor} 把标签从「${from}」改为「${to}」` : `${actor} 更新了标签${to ? `：「${to}」` : ''}`
    case 'debt_migrated':
      return `从技术债看板迁移过来（状态：${statusLabel(from)} → ${statusLabel(to)}）`
    case 'dependencies_resolved':
      return '前置的阻塞 Issue 都已完成，依赖已收齐'
    case 'webhook':
      return `代码仓库 webhook 把状态从「${statusLabel(from)}」改为「${statusLabel(to)}」`
    default: {
      const detail = from && to ? `：${from} → ${to}` : to ? ` → ${to}` : ''
      return `${actor} ${e.kind}${detail}`
    }
  }
}
