import type { TeamIssue } from '@/api/issue'

/**
 * Issue 列表 / 看板的筛选（v7 试用 P31：筛选支持多选）。
 *
 * 列表接口每个维度只收一个值（status、assigneeId、labelId 各一个）。多选的做法：
 * 某个维度只选了 1 个值 → 照旧交给服务端过滤；选了 2 个以上 → 这个维度不下发，
 * 由 matchesClientFilters 在已加载的列表上过滤。这样「未指派」（assigneeId=0）、关键字搜索
 * 这些服务端才有的能力都保留，多出来的请求量也最小。
 */
export interface IssueFilterState {
  status: string[]
  /** 优先级、来源保持单选 */
  priority: string
  /** 用户 id；'0' = 未指派 */
  assigneeId: string[]
  /** 标签 id */
  labelId: string[]
  source: string
  q: string
}

export function emptyFilters(): IssueFilterState {
  return { status: [], priority: '', assigneeId: [], labelId: [], source: '', q: '' }
}

export interface IssueListParams {
  status?: string
  priority?: string
  assigneeId?: string
  labelId?: string
  source?: string
  q?: string
}

/** 下发给列表接口的参数：多值维度不下发（留给客户端过滤）。 */
export function toServerParams(f: IssueFilterState): IssueListParams {
  return {
    status: f.status.length === 1 ? f.status[0] : undefined,
    priority: f.priority || undefined,
    assigneeId: f.assigneeId.length === 1 ? f.assigneeId[0] : undefined,
    labelId: f.labelId.length === 1 ? f.labelId[0] : undefined,
    source: f.source || undefined,
    q: f.q.trim() || undefined,
  }
}

/**
 * 多值维度的客户端过滤（只处理选了 2 个以上值的维度）。
 * labelNameById：标签 id → 标签名（Issue 上带的是标签名）。
 */
export function matchesClientFilters(
  issue: Pick<TeamIssue, 'status' | 'assigneeId' | 'labels'>,
  f: IssueFilterState,
  labelNameById: Record<string, string> = {},
): boolean {
  if (f.status.length >= 2 && !f.status.includes(issue.status)) return false
  if (f.assigneeId.length >= 2) {
    const mine = issue.assigneeId == null ? '0' : String(issue.assigneeId)
    if (!f.assigneeId.includes(mine)) return false
  }
  if (f.labelId.length >= 2) {
    const names = new Set(f.labelId.map(id => labelNameById[id]).filter(Boolean))
    // 标签多选是「或」：带其中任意一个标签就算命中
    if (!(issue.labels ?? []).some(l => names.has(l))) return false
  }
  return true
}

export function hasAnyFilter(f: IssueFilterState): boolean {
  return Boolean(f.status.length || f.priority || f.assigneeId.length || f.labelId.length || f.source || f.q.trim())
}

/** 保存视图时写的筛选条件：新字段用数组；单值时同时写旧字段，旧的视图数据照样能读。 */
export function serializeFilters(f: IssueFilterState, projectId: string): Record<string, unknown> {
  return {
    projectId,
    status: f.status.length === 1 ? f.status[0] : null,
    priority: f.priority || null,
    assigneeId: f.assigneeId.length === 1 ? f.assigneeId[0] : null,
    labelId: f.labelId.length === 1 ? f.labelId[0] : null,
    source: f.source || null,
    q: f.q.trim() || null,
    statuses: f.status,
    assigneeIds: f.assigneeId,
    labelIds: f.labelId,
  }
}

function asStringArray(v: unknown): string[] | null {
  if (!Array.isArray(v)) return null
  return v.map(x => String(x)).filter(Boolean)
}

function asString(v: unknown): string {
  return v === null || v === undefined ? '' : String(v)
}

/** 读保存的视图：有多选字段用多选字段，没有就退回旧的单值字段。数据非法返回 null。 */
export function parseFilters(raw: unknown): IssueFilterState | null {
  let obj: Record<string, unknown>
  try {
    obj = (typeof raw === 'string' ? JSON.parse(raw || '{}') : raw) as Record<string, unknown>
  } catch {
    return null
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return null
  const one = (v: unknown) => (v === null || v === undefined || v === '' ? [] : [String(v)])
  return {
    status: asStringArray(obj.statuses) ?? one(obj.status),
    priority: asString(obj.priority),
    assigneeId: asStringArray(obj.assigneeIds) ?? one(obj.assigneeId),
    labelId: asStringArray(obj.labelIds) ?? one(obj.labelId),
    source: asString(obj.source),
    q: asString(obj.q),
  }
}

// ── URL query（刷新后筛选保持；可以把它当书签发给别人）──

/** 写进地址栏的键：多值用逗号连接，没有值的维度不写 */
export const FILTER_QUERY_KEYS = ['status', 'priority', 'assignee', 'label', 'source', 'q'] as const

/** 筛选条件 → URL query（只带有值的维度；别的 query 参数不动，由调用方合并） */
export function filtersToQuery(f: IssueFilterState): Record<string, string> {
  const q: Record<string, string> = {}
  if (f.status.length) q.status = f.status.join(',')
  if (f.priority) q.priority = f.priority
  if (f.assigneeId.length) q.assignee = f.assigneeId.join(',')
  if (f.labelId.length) q.label = f.labelId.join(',')
  if (f.source) q.source = f.source
  if (f.q.trim()) q.q = f.q.trim()
  return q
}

/** 地址栏上的筛选键全部清掉（合并进 router.replace 的 query） */
export function stripFilterQuery(query: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(query)) {
    if (!(FILTER_QUERY_KEYS as readonly string[]).includes(k)) out[k] = v
  }
  return out
}

/** URL query → 筛选条件。数组形式的非法值（?status=a&status=b）忽略；空串当成没选 */
export function filtersFromQuery(query: Record<string, unknown>): IssueFilterState {
  const f = emptyFilters()
  const list = (v: unknown) => (typeof v === 'string'
    ? v.split(',').map(s => s.trim()).filter(Boolean) : [])
  const one = (v: unknown) => (typeof v === 'string' ? v : '')
  f.status = list(query.status)
  f.priority = one(query.priority)
  f.assigneeId = list(query.assignee)
  f.labelId = list(query.label)
  f.source = one(query.source)
  f.q = one(query.q).trim()
  return f
}
