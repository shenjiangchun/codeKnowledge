import { describe, expect, it } from 'vitest'
import { indexSemanticHits, orderSemanticResults } from '../semanticSearch'

describe('语义搜索页：扩展命中与测试代码（最终轮 #15）', () => {
  it('原查询命中的排前面、扩展命中排后面，两组各自保持原顺序', () => {
    const ordered = orderSemanticResults([
      { nodeId: 'a', expandedOnly: true },
      { nodeId: 'b', expandedOnly: false },
      { nodeId: 'c' },
      { nodeId: 'd', expandedOnly: true },
      { nodeId: 'e', expandedOnly: null },
    ])
    expect(ordered.map(r => r.nodeId)).toEqual(['b', 'c', 'e', 'a', 'd'])
  })

  it('不改传进来的数组', () => {
    const input = [{ nodeId: 'a', expandedOnly: true }, { nodeId: 'b' }]
    orderSemanticResults(input)
    expect(input.map(r => r.nodeId)).toEqual(['a', 'b'])
  })

  it('items 按 nodeId 索引；没有 nodeId 的丢掉；空输入给空表', () => {
    const index = indexSemanticHits([
      { nodeId: 'n1', similarityScore: 0.5, expandedOnly: true, isTest: false, matchedSubQueries: ['预订'] },
      { nodeId: '', similarityScore: 1 },
    ])
    expect(index.get('n1')).toMatchObject({ similarityScore: 0.5, expandedOnly: true, isTest: false })
    expect(index.has('')).toBe(false)
    expect(indexSemanticHits(undefined).size).toBe(0)
    expect(indexSemanticHits(null).size).toBe(0)
  })
})
