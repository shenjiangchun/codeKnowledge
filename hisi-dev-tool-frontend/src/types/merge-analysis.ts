export interface FileDiff {
  filePath: string
  changeType: 'ADD' | 'MODIFY' | 'DELETE' | 'RENAME'
  additions: number
  deletions: number
  patch: string
}

export interface DiffResult {
  sourceBranch: string
  targetBranch: string
  totalFiles: number
  totalAdditions: number
  totalDeletions: number
  files: FileDiff[]
}

export interface AffectedEntryPoint {
  nodeId: string
  entryType: string
  httpMethod?: string
  urlPattern?: string
  className: string
  methodName: string
  /** 入口所属项目（跨服务时与当前项目不同） */
  projectPath?: string
  /** 入口所属微服务（spring.application.name；解析不出时为项目目录名） */
  serviceName?: string
  /** 原始入口标识：HTTP 为「动词 路径」，Feign 为「服务|动词 路径」，MQ 为「MQ:类.方法:topic」 */
  entryKey?: string
  /** 是否别的微服务的入口：隔着 Feign / Dubbo / HTTP / MQ 调用了本次变更的代码 */
  crossService?: boolean
}

export interface CallChainEdge {
  callerId: string
  callerName: string
  calleeId: string
  calleeName: string
  callType: string
}

export interface ImpactResult {
  affectedEntryPoints: AffectedEntryPoint[]
  callChainEdges: CallChainEdge[]
  businessImpactSummary: string
  riskLevel: 'HIGH' | 'MEDIUM' | 'LOW'
  /** 来自别的微服务的入口个数 */
  crossServiceEntryCount?: number
  /** 受影响入口所属的微服务（去重），当前项目排在最前 */
  affectedServices?: string[]
  /** 受影响的 HTTP 入口被哪些前端调用点调用（跨层边 CALLS_BACKEND 带出） */
  affectedFrontendCallers?: FrontendCaller[]
}

/** 受影响的前端调用点（跨层边 CALLS_BACKEND 带出）。 */
export interface FrontendCaller {
  /** 被调的后端入口（EntryPoint.entryId） */
  entryId: string
  /** 前端调用点 URL */
  url: string
  /** 前端源文件 */
  sourceFile: string
  /** 前端组件/页面 */
  componentName?: string
  /** 前端项目路径 */
  projectPath?: string
  /** 跨层边置信度：EXACT / INFERRED / AMBIGUOUS */
  confidence: string
}

export interface TestCase {
  description: string
  riskLevel: string
  reason: string
}

export interface TestCaseGroup {
  entryPointName?: string
  urlPattern?: string
  urlRoot?: string
  /** 这一组所属的微服务（跨服务时不同服务的入口不混在一组） */
  serviceName?: string
  coveredEntryCount?: number
  coveredMethods?: string
  /** 这一组覆盖的入口 nodeId（与受影响入口逐个对应） */
  coveredEntryIds?: string[]
  /** 模型没覆盖、按冒烟用例兜底生成的组 */
  degraded?: boolean
  riskLevel: string
  testCases: TestCase[]
}

export interface TestScopeResult {
  groups: TestCaseGroup[]
  regressionSuggestions: string[]
  /** 覆盖对账：coveredEntryCount 必须等于 totalEntryCount（缺的补一轮，仍缺的按冒烟用例兜底） */
  totalEntryCount?: number
  coveredEntryCount?: number
  batchCount?: number
  crossServiceEntryCount?: number
  /** 模型没覆盖、按冒烟用例兜底的入口数 */
  degradedEntryCount?: number
}

export interface MergeAnalysisEvent {
  seq: number
  type: string
  payload: Record<string, unknown>
}

export type MergeAnalysisStatus = 'idle' | 'running' | 'waiting_confirm' | 'completed' | 'error'
