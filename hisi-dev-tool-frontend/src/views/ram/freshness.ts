import type { GraphFreshness } from '@/types/ram'

/**
 * 项目现状报告的「数据新鲜度」提示条（只做判断和拼文案，不涉及界面）。
 *
 * 背景：项目现状、合入分析、架构诊断读的都是同一份图谱。源码改了之后图谱没有重建，
 * 图谱里就会有已经删掉的类——报告照样把它们当入口来分析。后端在报告里给了 freshness，
 * 这里把它变成页面上的一条提示：过期用警告色，一致用普通说明，旧报告（没有这个字段）不显示。
 *
 * 注意：这里只提示，不给「重建图谱」的按钮——要不要重建图谱得由使用者自己决定。
 */

/** fresh：图谱和代码是同一个提交；stale：不是同一个提交，或图谱里有源码中已不存在的类；unknown：说不清 */
export type FreshnessKind = 'fresh' | 'stale' | 'unknown'

/** 提示条上要显示的内容 */
export interface FreshnessBanner {
  kind: FreshnessKind
  /** 提示条的抬头 */
  title: string
  /** 后端给的一两句结论，原样显示 */
  summary: string
  /** 图谱构建时间（本地时间，精确到分）；图谱没记录时为空串 */
  graphTime: string
  graphCommit: string
  graphBranch: string | null
  codeCommit: string
  /** 后端格式化好的提交时间；读不到为 null */
  codeCommitTime: string | null
  /** 被过滤掉的过期入口数（所属的类在源码里已经不存在）；0 = 没有 */
  filteredCount: number
  /** 被过滤掉的入口举例，最多 STALE_EXAMPLE_LIMIT 个 */
  filteredExamples: string[]
}

/** 举例最多列几个 */
export const STALE_EXAMPLE_LIMIT = 5

const TITLES: Record<FreshnessKind, string> = {
  fresh: '数据新鲜度',
  stale: '图谱可能已过期',
  unknown: '无法判断图谱新旧',
}

function text(v: unknown): string | null {
  return typeof v === 'string' && v.trim() ? v.trim() : null
}

function nonNegativeInt(v: unknown): number {
  return typeof v === 'number' && Number.isFinite(v) && v > 0 ? Math.floor(v) : 0
}

/** 和后端同一个规则：一边是另一边的前缀就算同一个提交（图库里可能只记了短提交号） */
function sameCommit(a: string, b: string): boolean {
  return a.startsWith(b) || b.startsWith(a)
}

/** 图谱过期了吗：有过期类、或和代码不是同一个提交 → 过期；两边提交都读得到又对得上 → 一致；其余说不清 */
export function judgeFreshness(f: GraphFreshness): FreshnessKind {
  if (nonNegativeInt(f.stale_classes) > 0) return 'stale'
  const graph = text(f.graph_commit)
  const code = text(f.code_commit)
  if (graph && code) return sameCommit(graph, code) ? 'fresh' : 'stale'
  return 'unknown'
}

/** ISO 时间 → 本地的「年-月-日 时:分」；没有或认不出时返回空串 */
export function formatLocalMinute(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

function isRecord(v: unknown): v is Record<string, unknown> {
  return v != null && typeof v === 'object' && !Array.isArray(v)
}

/**
 * 从项目现状报告里读出提示条的内容。
 * 报告里没有 freshness（旧报告，后端还没给这个字段）时返回 null：整块不显示，不猜。
 */
export function readFreshnessBanner(report: Record<string, unknown> | null | undefined): FreshnessBanner | null {
  const raw = report?.['freshness']
  // 字段在但不是对象：数据不对，同样当作没有
  if (!isRecord(raw)) return null
  const f = raw as GraphFreshness
  const kind = judgeFreshness(f)

  const filtered = report?.['stale_entry_points_filtered']
  const examples = report?.['stale_entry_examples']
  const filteredCount = Math.max(nonNegativeInt(filtered), nonNegativeInt(f.stale_classes))
  const exampleList = (Array.isArray(examples) ? examples : []).map(text).filter((s): s is string => s != null)

  return {
    kind,
    title: TITLES[kind],
    summary: text(f.summary) ?? '',
    graphTime: formatLocalMinute(f.graph_generated_at),
    graphCommit: text(f.graph_commit) ?? '',
    graphBranch: text(f.graph_branch),
    codeCommit: text(f.code_commit) ?? '',
    codeCommitTime: text(f.code_commit_time),
    filteredCount,
    filteredExamples: exampleList.slice(0, STALE_EXAMPLE_LIMIT),
  }
}

const FRESHNESS_HEAD = '> **数据新鲜度**：'

/**
 * 去掉报告正文开头那一段「数据新鲜度」引用块：后端把这句结论写在了正文第一行（导出件里要用），
 * 而页面上已经有了提示条，同一句话不在一页里出现两次。只动确实以它开头的正文；
 * 后面的内容（确定性扫描结论、分隔线、正文）原样保留——只有紧跟着的那条分隔线一并去掉，
 * 免得正文最上面顶出一条横线。不是这个形状就原样返回。
 */
export function stripFreshnessPreamble(markdown: string): string {
  if (!markdown.startsWith(FRESHNESS_HEAD)) return markdown
  const end = markdown.indexOf('\n\n')
  if (end < 0) return ''
  const rest = markdown.slice(end + 2)
  return rest.startsWith('---\n\n') ? rest.slice(5) : rest
}
