import dagre from '@dagrejs/dagre'
import { chartColors } from '@/constants/chartColors'
import type { GraphNode, GraphEdge, BridgeType } from '@/api/knowledgeGraph'

export interface FlowNode {
  readonly id: string
  readonly x: number
  readonly y: number
  readonly width: number
  readonly height: number
  readonly name: string
  readonly className: string
  readonly description?: string
  readonly bridgeType?: BridgeType
  readonly callType: string
  readonly depth: number
  readonly isEntry: boolean
  readonly inCycle: boolean
  readonly sources: ReadonlySet<string>
  /** 跨服务调用链：节点所属微服务；external = 目标未解析的占位节点 */
  readonly serviceName?: string | null
  readonly projectPath?: string | null
  readonly nodeType?: string
}

export interface FlowEdge {
  readonly from: string
  readonly to: string
  readonly callType: string
  readonly isCycleEdge: boolean
  /** 跨服务弱依赖边（CALLS_REMOTE）或前后端跨层边（CALLS_BACKEND / ENTRY_TO_METHOD）：虚线渲染，带置信度 */
  readonly weak: boolean
  readonly confidence?: string | null
  readonly targetService?: string | null
  readonly points: readonly { readonly x: number; readonly y: number }[]
}

export interface FlowLayout {
  readonly nodes: readonly FlowNode[]
  readonly edges: readonly FlowEdge[]
  readonly width: number
  readonly height: number
}

export const BRIDGE_COLORS: Readonly<Record<BridgeType, string>> = {
  MAPPER: chartColors.success,
  JPA: chartColors.primary,
  MQ: chartColors.warn,
  FEIGN: chartColors.danger,
  HTTP: '#f5d44d',
  ASPECT: '#b37feb',
  DIRECT: chartColors.textMuted,
} as const

/** 跨服务弱依赖边的颜色（与环边的区别：环边是灰色虚线，弱依赖边是这个颜色的短虚线） */
export const REMOTE_EDGE_COLOR = '#d9822b'
/** 目标未解析的占位节点颜色 */
export const EXTERNAL_NODE_COLOR = '#c0c4cc'

/** 前后端跨层节点的边框色：ApiClient / Component / EntryPoint */
export const CROSS_LAYER_NODE_COLORS: Readonly<Record<string, string>> = {
  ApiClient: '#13c2c2',
  Component: '#eb2f96',
  EntryPoint: '#722ed1',
} as const

/** 微服务配色：按服务名稳定取色，同一服务在所有图里颜色一致 */
const SERVICE_PALETTE = [chartColors.primary, '#9b6bff', '#13c2c2', '#eb2f96', '#52c41a', '#fa8c16', '#2f54eb', '#a0d911'] as const

export function serviceColor(service: string | null | undefined, fallback = chartColors.primary): string {
  if (!service) return fallback
  let hash = 0
  for (let i = 0; i < service.length; i++) hash = (hash * 31 + service.charCodeAt(i)) >>> 0
  return SERVICE_PALETTE[hash % SERVICE_PALETTE.length]
}

const NODE_W = 220
const NODE_H_BASE = 56
const NODE_H_DESC = 80
/** 同一对节点上的并行边之间错开的像素 */
const PARALLEL_EDGE_SPACING = 18

export function computeFlowLayout(
  nodes: readonly GraphNode[],
  edges: readonly GraphEdge[],
  direction: 'TB' | 'BT' | 'LR' = 'TB',
  entrySources?: ReadonlyMap<string, ReadonlySet<string>>,
): FlowLayout {
  const g = new dagre.graphlib.Graph({ directed: true })
  g.setGraph({ rankdir: direction, nodesep: 40, ranksep: 60, marginx: 30, marginy: 30 })
  g.setDefaultEdgeLabel(() => ({}))

  for (const n of nodes) {
    const h = n.description ? NODE_H_DESC : NODE_H_BASE
    g.setNode(n.id, { width: NODE_W, height: h })
  }

  // 同一对节点之间可能有多条边（Feign 与 RestTemplate 调到同一个方法；同一对节点上一条项目内边一条跨服务边）：
  // dagre 只认一条，其余的按同一组路径渲染时横向错开，避免完全重叠
  const pairCount = new Map<string, number>()
  for (const e of edges) {
    const key = `${e.source}\u0001${e.target}`
    const n = (pairCount.get(key) ?? 0) + 1
    pairCount.set(key, n)
    if (n === 1) g.setEdge(e.source, e.target)
  }

  dagre.layout(g)

  const entryIds = new Set<string>()
  for (const n of nodes) {
    if (n.depth === 0) entryIds.add(n.id)
  }

  const flowNodes: FlowNode[] = nodes.map((n) => {
    const laid = g.node(n.id)
    const h = n.description ? NODE_H_DESC : NODE_H_BASE
    return {
      id: n.id,
      x: laid?.x ?? 0,
      y: laid?.y ?? 0,
      width: NODE_W,
      height: h,
      name: n.name,
      className: n.className,
      description: n.description,
      callType: n.callType,
      depth: n.depth,
      isEntry: entryIds.has(n.id),
      inCycle: n.inCycle,
      sources: entrySources?.get(n.id) ?? new Set<string>(),
      serviceName: n.serviceName ?? undefined,
      projectPath: n.projectPath ?? undefined,
      nodeType: n.nodeType ?? undefined,
    }
  })

  const pairSeen = new Map<string, number>()
  const flowEdges: FlowEdge[] = edges.map((e) => {
    const ge = g.edge(e.source, e.target)
    const base = ge?.points ?? []
    const key = `${e.source}\u0001${e.target}`
    const total = pairCount.get(key) ?? 1
    const index = pairSeen.get(key) ?? 0
    pairSeen.set(key, index + 1)
    const offset = total > 1 ? (index - (total - 1) / 2) * PARALLEL_EDGE_SPACING : 0
    return {
      from: e.source,
      to: e.target,
      callType: e.callType,
      isCycleEdge: e.isCycleEdge,
      weak: e.remote === true || e.callType === 'CALLS_BACKEND' || e.callType === 'ENTRY_TO_METHOD',
      confidence: e.confidence ?? undefined,
      targetService: e.targetService ?? undefined,
      points: offset === 0 ? base : offsetPoints(base, offset),
    }
  })

  const graphInfo = g.graph()
  return {
    nodes: flowNodes,
    edges: flowEdges,
    width: graphInfo.width ?? 0,
    height: graphInfo.height ?? 0,
  }
}

/** 把路径整体沿「首尾连线」的法线方向平移，得到并行边的错开路径 */
function offsetPoints(points: readonly { readonly x: number; readonly y: number }[], offset: number) {
  if (points.length < 2) return points
  const dx = points[points.length - 1].x - points[0].x
  const dy = points[points.length - 1].y - points[0].y
  const len = Math.hypot(dx, dy) || 1
  const nx = -dy / len
  const ny = dx / len
  return points.map((p) => ({ x: p.x + nx * offset, y: p.y + ny * offset }))
}

export function buildEdgePath(points: readonly { readonly x: number; readonly y: number }[]): string {
  if (points.length === 0) return ''
  if (points.length === 1) return `M${points[0].x},${points[0].y}`

  const parts: string[] = [`M${points[0].x},${points[0].y}`]

  for (let i = 1; i < points.length - 1; i++) {
    const curr = points[i]
    const next = points[i + 1]
    const cx = curr.x
    const cy = curr.y
    const ex = (curr.x + next.x) / 2
    const ey = (curr.y + next.y) / 2
    if (i === 1) {
      parts.push(`Q${cx},${cy} ${ex},${ey}`)
    } else {
      parts.push(`T${ex},${ey}`)
    }
  }

  const last = points[points.length - 1]
  parts.push(`L${last.x},${last.y}`)

  return parts.join(' ')
}

/** 边上标签的位置（路径中点）：跨服务弱依赖边在图上标出「协议 · 置信度」 */
export function edgeMidpoint(points: readonly { readonly x: number; readonly y: number }[]): { x: number; y: number } | null {
  if (points.length < 2) return null
  const a = points[Math.floor((points.length - 1) / 2)]
  const b = points[Math.ceil((points.length - 1) / 2)]
  return { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 }
}

/** 节点左边框颜色：外部占位节点 → 灰；前后端跨层节点 → 各自的颜色；带微服务 → 服务色；其余沿用原来的规则 */
export function getNodeColor(node: FlowNode): string {
  if (node.nodeType === 'ExternalService') return EXTERNAL_NODE_COLOR
  if (node.nodeType && CROSS_LAYER_NODE_COLORS[node.nodeType]) return CROSS_LAYER_NODE_COLORS[node.nodeType]
  if (node.serviceName) return serviceColor(node.serviceName)
  if (node.bridgeType) return BRIDGE_COLORS[node.bridgeType]
  if (node.inCycle) return '#f0a020'
  return chartColors.primary
}
