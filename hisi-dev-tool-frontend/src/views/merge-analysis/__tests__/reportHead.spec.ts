import { describe, expect, it } from 'vitest'
import type { ImpactResult } from '@/types/merge-analysis'
import { conflictTone, entryLabel, MAX_ITEMS, mergeReportHead } from '../reportHead'

const base: ImpactResult = {
  affectedEntryPoints: [],
  callChainEdges: [],
  businessImpactSummary: '摘要',
  riskLevel: 'HIGH',
}

const entry = (over: Record<string, unknown> = {}) => ({
  nodeId: 'n1', entryType: 'HTTP', className: 'com.a.OldController', methodName: 'list', ...over,
})

describe('mergeReportHead', () => {
  it('没有影响面结果时不出行', () => {
    expect(mergeReportHead(null)).toEqual([])
    expect(mergeReportHead(undefined, { mergeConflict: { status: 'CONFLICT', conflictCount: 1, conflictFiles: ['a'] } } as never)).toEqual([])
  })

  it('旧会话（没有新字段）不出行，不凭空编结论', () => {
    expect(mergeReportHead(base)).toEqual([])
  })

  it('无冲突是绿色，有冲突是红色并列出冲突文件', () => {
    const none = mergeReportHead({ ...base, mergeConflict: { status: 'NONE', conflictCount: 0, conflictFiles: [], summary: '无冲突' } })
    expect(none).toHaveLength(1)
    expect(none[0]).toMatchObject({ key: 'conflict', tone: 'success', title: '无冲突' })
    expect(none[0].items).toBeUndefined()

    const conflict = mergeReportHead({
      ...base,
      mergeConflict: { status: 'CONFLICT', conflictCount: 2, conflictFiles: ['a/x.java', 'b/y.java'], summary: '有 2 个文件冲突' },
    })
    expect(conflict[0]).toMatchObject({ tone: 'danger', title: '有 2 个文件冲突', items: ['a/x.java', 'b/y.java'] })
  })

  it('无法判定时带出原因', () => {
    const rows = mergeReportHead({
      ...base,
      mergeConflict: { status: 'UNKNOWN', conflictCount: 0, conflictFiles: [], reason: '不是 Git 仓库' },
    })
    expect(rows[0]).toMatchObject({ tone: 'warning', title: '无法判定', note: '不是 Git 仓库' })
  })

  it('冲突结论优先取 diff 结果里的那份', () => {
    const rows = mergeReportHead(
      { ...base, mergeConflict: { status: 'CONFLICT', conflictCount: 3, conflictFiles: [], summary: '有 3 个文件冲突' } },
      { mergeConflict: { status: 'NONE', conflictCount: 0, conflictFiles: [], summary: '无冲突' } } as never,
    )
    expect(rows[0]).toMatchObject({ tone: 'success', title: '无冲突' })
  })

  it('图谱过期且过滤了入口：黄色，写明过滤了个数并举例', () => {
    const rows = mergeReportHead({
      ...base,
      freshnessSummary: '图谱构建于 2026-11-01，图谱落后于代码',
      staleEntryPointsFiltered: 3,
      staleEntryPointExamples: ['OldController.list GET /old/list', 'OldController.list GET /old/list', 'OldController.get GET /old/{id}'],
      staleClassExamples: ['com.a.OldController'],
    })
    expect(rows).toHaveLength(1)
    expect(rows[0]).toMatchObject({
      key: 'freshness', tone: 'warning', title: '图谱构建于 2026-11-01，图谱落后于代码',
      note: '已过滤 3 个过期入口（所属的类在当前源码里已经不存在），没有为它们生成回归用例',
    })
    // 同一个入口出现两次只列一次
    expect(rows[0].items).toEqual(['OldController.list GET /old/list', 'OldController.get GET /old/{id}'])
  })

  it('图谱不过期：蓝色，只写新鲜度', () => {
    const rows = mergeReportHead({ ...base, freshnessSummary: '图谱与代码一致', staleEntryPointsFiltered: 0 })
    expect(rows[0]).toMatchObject({ tone: 'info', note: undefined, items: undefined })
  })

  it('将被移除的接口：HTTP 用「动词 路径」，Feign 用原始标识，最多 MAX_ITEMS 条', () => {
    const removed = [
      entry({ httpMethod: 'GET', urlPattern: '/old/list' }),
      entry({ entryType: 'FEIGN', entryKey: 'svc|POST /x' }),
      entry({ entryType: 'MQ' }),
      ...Array.from({ length: 12 }, (_, i) => entry({ httpMethod: 'GET', urlPattern: `/g/${i}` })),
    ]
    const rows = mergeReportHead({ ...base, removedEntryPoints: removed, removedEntryNote: '这些接口合并后不复存在' })
    expect(rows).toHaveLength(1)
    expect(rows[0]).toMatchObject({
      key: 'removed', tone: 'info',
      title: '15 个接口随本次合并一起移除，不需要为它们做回归',
      note: '这些接口合并后不复存在',
    })
    expect(rows[0].items).toHaveLength(MAX_ITEMS)
    expect(rows[0].items?.slice(0, 3)).toEqual(['GET /old/list', 'svc|POST /x', 'com.a.OldController.list'])
  })

  it('只剩后端拼好的整行时整行显示', () => {
    const rows = mergeReportHead({ ...base, reportHeader: ['数据新鲜度：读不到', '合并冲突：无冲突'] })
    expect(rows.map((r) => r.title)).toEqual(['数据新鲜度：读不到', '合并冲突：无冲突'])
    expect(rows.every((r) => r.tone === 'info')).toBe(true)
  })
})

describe('entryLabel / conflictTone', () => {
  it('入口写法', () => {
    expect(entryLabel(entry({ httpMethod: 'POST', urlPattern: '/a' }))).toBe('POST /a')
    expect(entryLabel(entry({ urlPattern: '/a' }))).toBe('/a')
    expect(entryLabel(entry())).toBe('com.a.OldController.list')
  })

  it('冲突配色：没给状态按无法判定处理', () => {
    expect(conflictTone('CONFLICT')).toBe('danger')
    expect(conflictTone('NONE')).toBe('success')
    expect(conflictTone('UNKNOWN')).toBe('warning')
    expect(conflictTone(undefined)).toBe('warning')
  })
})
