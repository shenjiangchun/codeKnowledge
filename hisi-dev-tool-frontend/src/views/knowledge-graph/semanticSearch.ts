/**
 * 语义搜索页上的几条展示规则（最终轮 #15，2026-12-20）。
 *
 * - 扩展命中（expandedOnly）：模型把问题拆成几路检索词（有的还会再走一次宽泛的兜底通道）。
 *   用户原话自己也是一路；只被拆出的检索词带进来、原话自己没召回的结果以前和原查询命中的混在一起、一样重，
 *   看着像「会议室预订」搜出了一堆不相干的东西。后端已经给它们降权，页面上再标出来，并整体排在原查询命中的后面。
 * - 测试代码（isTest）：默认不返回 src/test/ 下的方法；勾了「包含测试代码」才返回，并标出来。
 */
export interface SemanticHit {
  nodeId: string
  similarityScore?: number | null
  matchedSubQueries?: string[]
  expandedOnly?: boolean | null
  isTest?: boolean | null
}

/** 原查询命中的排前面，扩展命中排后面；两组各自保持后端给的排序。 */
export function orderSemanticResults<T extends { expandedOnly?: boolean | null }>(results: T[]): T[] {
  return results
    .map((hit, index) => ({ hit, index }))
    .sort((a, b) => Number(!!a.hit.expandedOnly) - Number(!!b.hit.expandedOnly) || a.index - b.index)
    .map(entry => entry.hit)
}

/** items 里和后端方法一一对应的附加信息，按 nodeId 索引 */
export function indexSemanticHits(items: SemanticHit[] | undefined | null): Map<string, SemanticHit> {
  const out = new Map<string, SemanticHit>()
  for (const item of items ?? []) {
    if (item && item.nodeId) out.set(item.nodeId, item)
  }
  return out
}

/** 结果卡右上角那几句话的说明（悬停提示用） */
export const EXPANDED_HIT_TITLE = '你的原话没有直接召回它，是模型拆出的检索词带进来的；已排在原查询命中的后面'
export const TEST_HIT_TITLE = '测试代码（src/test/ 下）：默认不返回，勾了「包含测试代码」才出现'

/** 分词区标题：这些是模型拆出来的检索词，不是搜索结果 */
export const SUB_QUERY_TITLE = '模型把问题拆成的几路检索词（不是搜索结果）。点一个只看它命中的方法'
