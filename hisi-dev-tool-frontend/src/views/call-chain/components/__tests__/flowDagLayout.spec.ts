import { describe, it, expect } from 'vitest'
import { computeFlowLayout, getNodeColor, serviceColor, edgeMidpoint, CROSS_LAYER_NODE_COLORS } from '../flowDagLayout'
import { mergeCallChainGraphs } from '../mergeGraphs'
import type { GraphEdge, GraphNode } from '@/api/knowledgeGraph'

const node = (id: string, extra: Partial<GraphNode> = {}): GraphNode => ({
  id,
  name: id.split('.').pop() || id,
  className: 'com.demo.A',
  depth: 0,
  inCycle: false,
  callType: 'DIRECT',
  ...extra,
})

const edge = (source: string, target: string, extra: Partial<GraphEdge> = {}): GraphEdge => ({
  source,
  target,
  callType: 'DIRECT',
  callLine: 1,
  isCycleEdge: false,
  ...extra,
})

describe('flowDagLayout — 跨服务调用链', () => {
  it('节点透传所属服务与占位节点类型，弱依赖边标 weak 并带置信度', () => {
    const layout = computeFlowLayout(
      [
        node('order.place', { serviceName: 'order-service', projectPath: 'C:/p/order-service' }),
        node('user.getUser', { serviceName: 'user-service', projectPath: 'C:/p/user-service' }),
        node('external:FEIGN:user-service:StockClient.deduct', { nodeType: 'ExternalService', serviceName: 'user-service' }),
      ],
      [
        edge('order.place', 'user.getUser', { remote: true, callType: 'FEIGN', confidence: 'EXACT', targetService: 'user-service' }),
        edge('order.place', 'user.getUser', { remote: false, callType: 'DIRECT' }),
        edge('order.place', 'external:FEIGN:user-service:StockClient.deduct', { remote: true, callType: 'FEIGN', confidence: 'UNRESOLVED' }),
      ],
    )
    const byId = Object.fromEntries(layout.nodes.map(n => [n.id, n]))
    expect(byId['user.getUser'].serviceName).toBe('user-service')
    expect(byId['external:FEIGN:user-service:StockClient.deduct'].nodeType).toBe('ExternalService')
    const weak = layout.edges.filter(e => e.weak)
    expect(weak).toHaveLength(2)
    expect(weak[0].confidence).toBe('EXACT')
    expect(layout.edges.filter(e => !e.weak)).toHaveLength(1)
    // 占位节点灰色、带服务的节点按服务取色
    expect(getNodeColor(byId['external:FEIGN:user-service:StockClient.deduct'])).toBe('#c0c4cc')
    expect(getNodeColor(byId['user.getUser'])).toBe(serviceColor('user-service'))
    expect(serviceColor('user-service')).toBe(serviceColor('user-service'))
  })

  it('前后端跨层边（CALLS_BACKEND / ENTRY_TO_METHOD）标 weak 并带置信度；跨层节点按类型取色', () => {
    const layout = computeFlowLayout(
      [
        node('D:/web:UserList', { nodeType: 'Component' }),
        node('D:/web:src/api/user.ts:GET /v2/users', { nodeType: 'ApiClient' }),
        node('D:/backend:Entry#GET /v2/users', { nodeType: 'EntryPoint' }),
        node('D:/backend:com.demo.UserController.get.1', {}),
      ],
      [
        edge('D:/web:src/api/user.ts:GET /v2/users', 'D:/backend:Entry#GET /v2/users', { callType: 'CALLS_BACKEND', confidence: 'EXACT' }),
        edge('D:/backend:Entry#GET /v2/users', 'D:/backend:com.demo.UserController.get.1', { callType: 'ENTRY_TO_METHOD' }),
        edge('D:/web:UserList', 'D:/web:src/api/user.ts:GET /v2/users', { callType: 'INVOKES' }),
      ],
    )
    const weak = layout.edges.filter(e => e.weak)
    expect(weak.map(e => e.callType)).toEqual(['CALLS_BACKEND', 'ENTRY_TO_METHOD'])
    expect(weak[0].confidence).toBe('EXACT')
    expect(layout.edges.filter(e => !e.weak)).toHaveLength(1)
    const byId = Object.fromEntries(layout.nodes.map(n => [n.id, n]))
    expect(getNodeColor(byId['D:/web:UserList'])).toBe(CROSS_LAYER_NODE_COLORS.Component)
    expect(getNodeColor(byId['D:/web:src/api/user.ts:GET /v2/users'])).toBe(CROSS_LAYER_NODE_COLORS.ApiClient)
    expect(getNodeColor(byId['D:/backend:Entry#GET /v2/users'])).toBe(CROSS_LAYER_NODE_COLORS.EntryPoint)
  })

  it('同一对节点上的并行边（Feign 与 RestTemplate 调到同一个方法）路径错开，不再完全重叠', () => {
    const layout = computeFlowLayout(
      [node('a'), node('b')],
      [
        edge('a', 'b', { remote: true, callType: 'FEIGN' }),
        edge('a', 'b', { remote: true, callType: 'HTTP' }),
      ],
    )
    expect(layout.edges).toHaveLength(2)
    const [e1, e2] = layout.edges
    expect(e1.points.length).toBeGreaterThan(1)
    const mid1 = edgeMidpoint(e1.points)!
    const mid2 = edgeMidpoint(e2.points)!
    expect(Math.hypot(mid1.x - mid2.x, mid1.y - mid2.y)).toBeGreaterThan(10)
    // 两条并行边对称分布在原路径两侧：原路径（单条边、不偏移）正好在两者中间
    const single = computeFlowLayout([node('a'), node('b')], [edge('a', 'b')])
    const midSingle = edgeMidpoint(single.edges[0].points)!
    expect((mid1.x + mid2.x) / 2).toBeCloseTo(midSingle.x, 5)
    expect((mid1.y + mid2.y) / 2).toBeCloseTo(midSingle.y, 5)
  })
})

describe('mergeGraphs — 合并多入口图时不丢并行边', () => {
  it('同一对节点上一条项目内边、一条跨服务边，两条都保留', () => {
    const data = {
      entryId: 'a',
      entryType: 'METHOD',
      entryKey: 'a',
      maxDepth: 1,
      totalNodes: 2,
      nodes: [node('a', { depth: 0 }), node('b', { depth: 1 })],
      edges: [
        edge('a', 'b', { callType: 'DIRECT' }),
        edge('a', 'b', { remote: true, callType: 'FEIGN', confidence: 'EXACT' }),
      ],
      cycles: [],
      cycleCount: 0,
      nodesInCycle: [],
    }
    const merged = mergeCallChainGraphs([{ entryFqn: 'com.demo.A.a', data }])
    expect(merged.edges).toHaveLength(2)
    expect(merged.edges.filter(e => e.remote)).toHaveLength(1)
  })
})
