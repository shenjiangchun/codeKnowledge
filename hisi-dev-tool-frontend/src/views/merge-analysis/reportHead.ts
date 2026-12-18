import type { AffectedEntryPoint, DiffResult, ImpactResult, MergeConflict } from '@/types/merge-analysis'

/** 合入分析报告开头那几行事实的展示方式：每行一个结论，按轻重配色 */
export type HeadTone = 'success' | 'warning' | 'danger' | 'info'

export interface ReportHeadRow {
  key: string
  label: string
  tone: HeadTone
  title: string
  /** 一句补充说明 */
  note?: string
  /** 结论背后的条目（冲突文件、被移除的接口、被过滤的入口），最多 MAX_ITEMS 条 */
  items?: string[]
}

/** 结论行里最多列几条明细；再多的后端已经在 summary 里用「等」收尾 */
export const MAX_ITEMS = 8

/** 入口的可读写法：HTTP 用「动词 路径」，其余用原始标识，都没有才拼「类.方法」 */
export function entryLabel(ep: AffectedEntryPoint): string {
  if (ep.urlPattern) return `${ep.httpMethod ? ep.httpMethod + ' ' : ''}${ep.urlPattern}`
  return ep.entryKey || `${ep.className}.${ep.methodName}`
}

export function conflictTone(status?: string): HeadTone {
  if (status === 'CONFLICT') return 'danger'
  if (status === 'NONE') return 'success'
  return 'warning'
}

function uniq(items: string[]): string[] {
  return [...new Set(items.filter((s) => !!s))]
}

/**
 * 影响面结果 → 报告开头的结论行：合并冲突 → 数据新鲜度（含过滤掉的过期入口）→ 将被移除的接口。
 * 这几项都是后端算好的事实（不依赖模型）；旧会话的事件里没有这些字段，一行都不出。
 * 冲突结论优先取 diff 结果里的（驳回后影响面重跑时带的是那一次的结论）。
 */
export function mergeReportHead(impact: ImpactResult | null | undefined, diff?: DiffResult | null): ReportHeadRow[] {
  if (!impact) return []
  const rows: ReportHeadRow[] = []

  const conflict: MergeConflict | null | undefined = diff?.mergeConflict ?? impact.mergeConflict
  if (conflict) {
    const status = conflict.status
    rows.push({
      key: 'conflict',
      label: '合并冲突',
      tone: conflictTone(status),
      title: conflict.summary
        || (status === 'CONFLICT' ? `有 ${conflict.conflictCount} 个文件冲突` : status === 'NONE' ? '无冲突' : '无法判定'),
      note: status === 'UNKNOWN' ? conflict.reason || undefined : undefined,
      items: status === 'CONFLICT' ? uniq(conflict.conflictFiles || []).slice(0, MAX_ITEMS) : undefined,
    })
  }

  if (impact.freshnessSummary) {
    const filtered = impact.staleEntryPointsFiltered ?? 0
    rows.push({
      key: 'freshness',
      label: '数据新鲜度',
      tone: filtered > 0 ? 'warning' : 'info',
      title: impact.freshnessSummary,
      note: filtered > 0
        ? `已过滤 ${filtered} 个过期入口（所属的类在当前源码里已经不存在），没有为它们生成回归用例`
        : undefined,
      items: filtered > 0 ? uniq(impact.staleEntryPointExamples || []).slice(0, MAX_ITEMS) : undefined,
    })
  }

  const removed = impact.removedEntryPoints || []
  if (removed.length) {
    rows.push({
      key: 'removed',
      label: '将被移除的接口',
      tone: 'info',
      title: `${removed.length} 个接口随本次合并一起移除，不需要为它们做回归`,
      note: impact.removedEntryNote || undefined,
      items: uniq(removed.map(entryLabel)).slice(0, MAX_ITEMS),
    })
  }

  // 结构化字段一个都没有、只剩后端拼好的整行时，整行照着显示
  if (!rows.length && impact.reportHeader?.length) {
    return impact.reportHeader.map((line, i) => ({ key: `head-${i}`, label: '报告说明', tone: 'info', title: line }))
  }
  return rows
}
