import { describe, expect, it } from 'vitest'
import type { CrossServiceEdge } from '@/api/knowledgeGraph'
import { bridgeStatsMismatch, protocolConfidenceCards } from '../crossServiceStats'

function edge(protocol: string, confidence: string): CrossServiceEdge {
  return {
    callerId: 'a', callerClassName: 'A', callerMethodName: 'a', callerProject: '/p',
    calleeId: 'b', calleeClassName: 'B', calleeMethodName: 'b', protocol, confidence,
  }
}

describe('protocolConfidenceCards：卡片和表格用同一批边', () => {
  it('按协议 × 置信度数，数量多的在前', () => {
    const cards = protocolConfidenceCards([
      edge('HTTP', 'EXACT'), edge('FEIGN', 'EXACT'), edge('FEIGN', 'EXACT'), edge('FEIGN', 'INFERRED'),
    ])
    expect(cards).toEqual([
      { protocol: 'FEIGN', confidence: 'EXACT', count: 2 },
      { protocol: 'FEIGN', confidence: 'INFERRED', count: 1 },
      { protocol: 'HTTP', confidence: 'EXACT', count: 1 },
    ])
  })

  it('空的协议 / 置信度归到「未知」；没有边就没有卡片', () => {
    expect(protocolConfidenceCards([edge('', ''), edge(' ', '')]))
      .toEqual([{ protocol: '未知', confidence: 'UNKNOWN', count: 2 }])
    expect(protocolConfidenceCards([])).toEqual([])
  })
})

describe('bridgeStatsMismatch：统计卡片和桥接列表对不上时给一句提示', () => {
  it('相等、或者两边都是 0，不提示；不相等才提示', () => {
    expect(bridgeStatsMismatch({ totalBridges: 70 }, 70)).toBe('')
    expect(bridgeStatsMismatch({ totalBridges: 0 }, 0)).toBe('')
    expect(bridgeStatsMismatch({ totalBridges: 0 }, 70)).toContain('统计 0 条，列表 70 行')
  })
})
