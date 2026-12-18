import { describe, expect, it } from 'vitest'
import type { GraphFreshness } from '@/types/ram'
import {
  formatLocalMinute,
  judgeFreshness,
  readFreshnessBanner,
  STALE_EXAMPLE_LIMIT,
  stripFreshnessPreamble,
  type FreshnessBanner,
} from '../freshness'

/** 用本地时间造一个 ISO 串：断言里的期望值不受运行机器的时区影响 */
const localIso = (y: number, mo: number, d: number, h = 0, mi = 0) => new Date(y, mo - 1, d, h, mi).toISOString()

const report = (freshness: unknown, extra: Record<string, unknown> = {}): Record<string, unknown> =>
  ({ project_path: '/repos/svc', markdown_report: '报告正文', success: true, freshness, ...extra })

/** 试用时的真实情形：286 个入口里 51 个属于源码里已经删掉的类 */
const staleFreshness: GraphFreshness = {
  summary: '图谱构建于 2026-11-01 10:00，对应提交 aaa111（master）；代码当前提交是 bbb222，图谱落后于代码；图谱里有 51 个类在源码里已经不存在，已过滤',
  graph_commit: 'aaa111',
  graph_branch: 'master',
  graph_generated_at: localIso(2026, 11, 1, 10, 0),
  code_commit: 'bbb222',
  code_commit_time: '2026-12-14 18:20',
  stale_classes: 51,
  stale_examples: ['com.hisi.old.OldController'],
  source_scan_applicable: true,
}
const staleReport = report(staleFreshness, {
  stale_entry_points_filtered: 51,
  stale_entry_examples: ['OldController', 'OldService', 'OldDao', 'OldTask', 'OldJob', 'OldUtil'],
})

describe('判断图谱过期 / 一致 / 说不清', () => {
  it('图谱和代码是同一个提交、也没有过期的类：一致', () => {
    expect(judgeFreshness({ graph_commit: 'abc123', code_commit: 'abc123', stale_classes: 0 })).toBe('fresh')
    // 图库里只记了短提交号：也算同一个（和后端是同一个规则）
    expect(judgeFreshness({ graph_commit: 'abc123', code_commit: 'abc1234567890' })).toBe('fresh')
  })

  it('图谱里有源码中已经不存在的类：过期（哪怕提交号对得上）', () => {
    expect(judgeFreshness({ graph_commit: 'abc', code_commit: 'abc', stale_classes: 51 })).toBe('stale')
  })

  it('提交对不上：过期', () => {
    expect(judgeFreshness({ graph_commit: 'aaa111', code_commit: 'bbb222', stale_classes: 0 })).toBe('stale')
    expect(judgeFreshness(staleFreshness)).toBe('stale')
  })

  it('提交读不到（图谱没记、代码不是 git 仓库）：说不清，不冒充一致', () => {
    expect(judgeFreshness({ graph_generated_at: '2026-12-01T00:00:00Z', stale_classes: 0 })).toBe('unknown')
    expect(judgeFreshness({ graph_commit: 'abc', stale_classes: 0 })).toBe('unknown')
    expect(judgeFreshness({ code_commit: 'abc', source_scan_applicable: false })).toBe('unknown')
    expect(judgeFreshness({})).toBe('unknown')
  })
})

describe('从项目现状报告里读出提示条', () => {
  it('过期：警告色，原样显示结论、构建时间和提交，写明过滤了多少入口并举前几个例子', () => {
    const banner = readFreshnessBanner(staleReport)
    expect(banner).toEqual({
      kind: 'stale',
      title: '图谱可能已过期',
      summary: '图谱构建于 2026-11-01 10:00，对应提交 aaa111（master）；代码当前提交是 bbb222，图谱落后于代码；图谱里有 51 个类在源码里已经不存在，已过滤',
      graphTime: '2026-11-01 10:00',
      graphCommit: 'aaa111',
      graphBranch: 'master',
      codeCommit: 'bbb222',
      codeCommitTime: '2026-12-14 18:20',
      filteredCount: 51,
      filteredExamples: ['OldController', 'OldService', 'OldDao', 'OldTask', 'OldJob'],
    } satisfies FreshnessBanner)
    expect(banner?.filteredExamples).toHaveLength(STALE_EXAMPLE_LIMIT)
  })

  it('一致：普通的「数据新鲜度」说明，没有过滤的入口就不提', () => {
    const banner = readFreshnessBanner(report({
      summary: '图谱构建于 2026-12-10 08:00，对应提交 abc123（main），与代码当前提交一致；抽查的类在源码里都还存在',
      graph_commit: 'abc123',
      graph_branch: 'main',
      graph_generated_at: localIso(2026, 12, 10, 8, 0),
      code_commit: 'abc1234567',
      code_commit_time: '2026-12-09 22:10',
      stale_classes: 0,
      stale_examples: [],
      source_scan_applicable: true,
    }, { stale_entry_points_filtered: 0, stale_entry_examples: [] }))
    expect(banner).toMatchObject({
      kind: 'fresh',
      title: '数据新鲜度',
      graphCommit: 'abc123',
      codeCommit: 'abc1234567',
      filteredCount: 0,
      filteredExamples: [],
    })
  })

  it('旧报告（后端还没给 freshness）：返回 null，整块不显示、不去猜', () => {
    expect(readFreshnessBanner(null)).toBeNull()
    expect(readFreshnessBanner(undefined)).toBeNull()
    expect(readFreshnessBanner({ project_path: '/repos/svc', markdown_report: '报告正文', success: true })).toBeNull()
  })

  it('freshness 在但不是对象（数据不对）：同样不显示', () => {
    expect(readFreshnessBanner({ freshness: 'oops' })).toBeNull()
    expect(readFreshnessBanner({ freshness: [] })).toBeNull()
    expect(readFreshnessBanner({ freshness: null })).toBeNull()
  })

  it('缺的字段用空值补上：页面上不会出现 undefined / null 字样', () => {
    const banner = readFreshnessBanner(report({ summary: '图谱没有记录构建时间与对应的提交；代码当前的提交读不到（不是 git 仓库）' }))
    expect(banner).toEqual({
      kind: 'unknown',
      title: '无法判断图谱新旧',
      summary: '图谱没有记录构建时间与对应的提交；代码当前的提交读不到（不是 git 仓库）',
      graphTime: '',
      graphCommit: '',
      graphBranch: null,
      codeCommit: '',
      codeCommitTime: null,
      filteredCount: 0,
      filteredExamples: [],
    })
  })

  it('顶层没有「过滤数」时退回 freshness 里的过期类数；负数、小数、字符串都不当成数量', () => {
    const onlyInFreshness = report({ graph_commit: 'a1', code_commit: 'b2', stale_classes: 3 })
    expect(readFreshnessBanner(onlyInFreshness)?.filteredCount).toBe(3)

    const junk = report({ graph_commit: 'a1', code_commit: 'b2', stale_classes: 'many' }, {
      stale_entry_points_filtered: -5,
      stale_entry_examples: 'nope',
    })
    expect(readFreshnessBanner(junk)).toMatchObject({ filteredCount: 0, filteredExamples: [] })
  })

  it('例子里有空值 / 不是字符串的：滤掉', () => {
    const banner = readFreshnessBanner(report({ stale_classes: 2 }, {
      stale_entry_points_filtered: 2,
      stale_entry_examples: ['OldA', null, '  ', 42, 'OldB'],
    }))
    expect(banner?.filteredExamples).toEqual(['OldA', 'OldB'])
  })
})

describe('图谱构建时间的显示', () => {
  it('ISO 时间 → 本地的「年-月-日 时:分」', () => {
    expect(formatLocalMinute(localIso(2026, 12, 15, 9, 5))).toBe('2026-12-15 09:05')
    expect(formatLocalMinute(localIso(2026, 1, 2, 23, 59))).toBe('2026-01-02 23:59')
  })

  it('没有 / 认不出：空串（页面上显示「未记录」）', () => {
    expect(formatLocalMinute(null)).toBe('')
    expect(formatLocalMinute(undefined)).toBe('')
    expect(formatLocalMinute('')).toBe('')
    expect(formatLocalMinute('昨天')).toBe('')
  })
})

describe('正文开头那段「数据新鲜度」的去掉', () => {
  it('只去掉开头那一段引用块（页面顶部已经有提示条）；后面的确定性扫描结论和正文原样保留', () => {
    const md = '> **数据新鲜度**：图谱构建于 2026-12-10，代码当前提交 abc1234。\n\n> **确定性扫描**：主源码 10 个文件、100 行。\n\n---\n\n# 项目现状\n\n正文。'
    expect(stripFreshnessPreamble(md)).toBe('> **确定性扫描**：主源码 10 个文件、100 行。\n\n---\n\n# 项目现状\n\n正文。')
  })

  it('新鲜度那段占多行也整个去掉；后面直接是分隔线时不出空开头', () => {
    const md = '> **数据新鲜度**：第一行\n> 第二行\n\n---\n\n# 标题'
    expect(stripFreshnessPreamble(md)).toBe('# 标题')
  })

  it('不是以这段开头的（模型自己写的引用块、旧报告）原样返回，不动', () => {
    const md = '> **数据新鲜度** 出现在中间\n\n正文'
    expect(stripFreshnessPreamble('正文里提到 **数据新鲜度**：不改\n\n' + md)).toBe('正文里提到 **数据新鲜度**：不改\n\n' + md)
    expect(stripFreshnessPreamble('> **确定性扫描**：……\n\n正文')).toBe('> **确定性扫描**：……\n\n正文')
    expect(stripFreshnessPreamble('')).toBe('')
  })
})
