import type { SuggestionTopic, TestScopeResult } from '@/types/merge-analysis'

/** 页面上回归建议的一组：主题名 + 这个主题下的建议 */
export interface SuggestionGroup {
  topic: string
  suggestions: string[]
}

/** 平铺清单里不属于任何主题的条目（比如平台自己的兜底说明）归到这一组 */
export const UNGROUPED_TOPIC = '其他'

/**
 * 回归建议怎么分组显示：模型归并成功时按主题分；归并没做 / 没成功 / 旧会话时是一组不带主题名的平铺清单。
 * 清单为空时返回空数组，整块不显示。
 */
export function groupSuggestions(scope: TestScopeResult | null | undefined): SuggestionGroup[] {
  const flat = scope?.regressionSuggestions ?? []
  if (!flat.length) return []
  const topics = (scope?.suggestionTopics ?? []).filter((t) => t && Array.isArray(t.suggestions) && t.suggestions.length)
  if (!topics.length) {
    return [{ topic: '', suggestions: flat }]
  }
  const grouped = new Set<string>()
  const groups: SuggestionGroup[] = topics.map((t: SuggestionTopic) => {
    t.suggestions.forEach((s) => grouped.add(s))
    return { topic: t.topic || UNGROUPED_TOPIC, suggestions: t.suggestions }
  })
  const rest = flat.filter((s) => !grouped.has(s))
  if (rest.length) {
    groups.push({ topic: UNGROUPED_TOPIC, suggestions: rest })
  }
  return groups
}

/**
 * 回归建议上面那一行说明。归并成功时写「N 条 → M 条」；想做但没做成时也写出来——
 * 用户看到还有重复的建议，得知道为什么。
 */
export function suggestionNote(scope: TestScopeResult | null | undefined): string {
  const note = scope?.suggestionConsolidationNote
  if (!note) return ''
  if (scope?.suggestionsConsolidated) return note
  return note.includes('保留归并前的清单') ? `${note}（建议里可能还有重复的说法）` : ''
}
