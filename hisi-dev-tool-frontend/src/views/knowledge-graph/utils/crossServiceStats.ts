import type { CrossServiceEdge } from '@/api/knowledgeGraph'

/**
 * 「跨服务调用」页签顶部那排小卡片（协议 × 置信度）的口径（v7 试用 P38）。
 *
 * 以前卡片调的是 /cross-service/stats：那是**全图库**的 CALLS_REMOTE 边统计，不按当前选中的项目过滤，
 * 而下面的表格是按项目过滤的——同一个页签里两套口径，卡片上的数和表格对不上。
 * 现在直接在表格用的那批边上数，卡片和表格永远是同一批数据。
 */
export interface ProtocolConfidenceCard {
  protocol: string
  confidence: string
  count: number
}

export function protocolConfidenceCards(edges: CrossServiceEdge[]): ProtocolConfidenceCard[] {
  const m = new Map<string, ProtocolConfidenceCard>()
  for (const e of edges) {
    const protocol = (e.protocol ?? '').trim() || '未知'
    const confidence = (e.confidence ?? '').trim() || 'UNKNOWN'
    const key = `${protocol}|${confidence}`
    const hit = m.get(key)
    if (hit) hit.count++
    else m.set(key, { protocol, confidence, count: 1 })
  }
  // 数量多的在前；一样多按协议、置信度的字母序，顺序稳定
  return [...m.values()].sort((a, b) => b.count - a.count || a.protocol.localeCompare(b.protocol) || a.confidence.localeCompare(b.confidence))
}

/**
 * 桥接统计卡片（总桥接数 / Feign / HTTP / MQ / Mapper / JPA）和它下面「桥接关系列表」的行数是否对得上。
 * 两边在后端是同一个查询条件（CALLS 边 + bridgeType + 项目路径），按理总相等；
 * 不相等说明加载途中出了问题（某个类型取失败），给用户一句提示。
 */
export function bridgeStatsMismatch(
  stats: { totalBridges: number },
  rows: number,
): string {
  if (!stats.totalBridges && !rows) return ''
  if (Number(stats.totalBridges) === rows) return ''
  return `统计卡片和下面的列表没对上（统计 ${stats.totalBridges} 条，列表 ${rows} 行）：可能有一部分没加载出来，点「刷新」重试。`
}
