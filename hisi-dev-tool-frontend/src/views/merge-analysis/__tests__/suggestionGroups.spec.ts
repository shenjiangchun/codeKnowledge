import { describe, expect, it } from 'vitest'
import type { TestScopeResult } from '@/types/merge-analysis'
import { groupSuggestions, suggestionNote, UNGROUPED_TOPIC } from '../suggestionGroups'

const scope = (over: Partial<TestScopeResult> = {}): TestScopeResult => ({ groups: [], regressionSuggestions: [], ...over })

describe('groupSuggestions', () => {
  it('没有建议时返回空，整块不显示', () => {
    expect(groupSuggestions(null)).toEqual([])
    expect(groupSuggestions(scope())).toEqual([])
  })

  it('旧会话 / 没做归并：一组不带主题名的平铺清单', () => {
    expect(groupSuggestions(scope({ regressionSuggestions: ['a', 'b'] }))).toEqual([{ topic: '', suggestions: ['a', 'b'] }])
    expect(groupSuggestions(scope({ regressionSuggestions: ['a'], suggestionTopics: [] }))).toEqual([{ topic: '', suggestions: ['a'] }])
  })

  it('归并成功：按主题分组；清单里不属于任何主题的条目（平台的兜底说明）归到「其他」', () => {
    const groups = groupSuggestions(scope({
      regressionSuggestions: ['认证', '订单', '9 个入口点模型未在测试组中覆盖'],
      suggestionTopics: [
        { topic: '认证与鉴权', suggestions: ['认证'] },
        { topic: '交易', suggestions: ['订单'] },
      ],
      suggestionsConsolidated: true,
    }))
    expect(groups).toEqual([
      { topic: '认证与鉴权', suggestions: ['认证'] },
      { topic: '交易', suggestions: ['订单'] },
      { topic: UNGROUPED_TOPIC, suggestions: ['9 个入口点模型未在测试组中覆盖'] },
    ])
  })

  it('主题名缺了归到「其他」，空主题丢掉', () => {
    const groups = groupSuggestions(scope({
      regressionSuggestions: ['a'],
      suggestionTopics: [{ topic: '', suggestions: ['a'] }, { topic: '空的', suggestions: [] }],
    }))
    expect(groups).toEqual([{ topic: UNGROUPED_TOPIC, suggestions: ['a'] }])
  })
})

describe('suggestionNote', () => {
  it('归并成功时照写', () => {
    expect(suggestionNote(scope({ suggestionsConsolidated: true, suggestionConsolidationNote: '已由模型按主题归并：61 条 → 18 条（5 个主题）' })))
      .toBe('已由模型按主题归并：61 条 → 18 条（5 个主题）')
  })

  it('想做但没做成：写明原因，并提示可能还有重复的说法', () => {
    expect(suggestionNote(scope({ suggestionsConsolidated: false, suggestionConsolidationNote: '模型归并没有成功，保留归并前的清单' })))
      .toBe('模型归并没有成功，保留归并前的清单（建议里可能还有重复的说法）')
  })

  it('条数少没做归并、或者没有说明：不出这一行', () => {
    expect(suggestionNote(scope({ suggestionConsolidationNote: '条数不到 10 条，没有做主题归并' }))).toBe('')
    expect(suggestionNote(scope())).toBe('')
    expect(suggestionNote(null)).toBe('')
  })
})
