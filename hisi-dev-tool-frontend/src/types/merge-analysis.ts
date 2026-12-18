export interface FileDiff {
  filePath: string
  changeType: 'ADD' | 'MODIFY' | 'DELETE' | 'RENAME'
  additions: number
  deletions: number
  patch: string
}

/** 合并冲突结论：试合并一次看有没有文本冲突；判定不了（不是 Git 仓库、分支找不到等）如实写原因 */
export interface MergeConflict {
  /** NONE 无冲突 / CONFLICT 有冲突 / UNKNOWN 无法判定 */
  status: 'NONE' | 'CONFLICT' | 'UNKNOWN'
  conflictCount: number
  conflictFiles: string[]
  /** 只有 UNKNOWN 才有 */
  reason?: string
  /** 给人看的一句话结论 */
  summary?: string
}

export interface DiffResult {
  sourceBranch: string
  targetBranch: string
  totalFiles: number
  totalAdditions: number
  totalDeletions: number
  files: FileDiff[]
  /** 旧会话没有这个字段 */
  mergeConflict?: MergeConflict | null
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
  // ── 以下为后补的字段：旧会话的事件里没有，读回来是 undefined / null ──
  /** 合并冲突结论（取自 diff 结果） */
  mergeConflict?: MergeConflict | null
  /** 将被移除的接口：所属的类被这次合并删掉了，合并后不复存在，不需要为它们做回归 */
  removedEntryPoints?: AffectedEntryPoint[] | null
  removedEntryCount?: number
  /** 给人看的一句说明：这些接口合并后不复存在，不需要为它们做回归 */
  removedEntryNote?: string | null
  /** 图谱构建于某时 / 某提交 → 代码当前提交；一行文字 */
  freshnessSummary?: string | null
  /** 受影响入口里，所属的类在当前源码里已经不存在、被过滤掉的个数 */
  staleEntryPointsFiltered?: number
  /** 被过滤掉的过期入口举例（类.方法 + 动词 路径） */
  staleEntryPointExamples?: string[] | null
  staleClassExamples?: string[] | null
  /** 报告开头的几行（后端拼好的）：数据新鲜度、合并冲突结论、将被移除的接口、已过滤的过期入口 */
  reportHeader?: string[] | null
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
  // ── 回归建议按主题归并（后补的字段，旧会话里没有）──
  /** 归并成功后的分组：regressionSuggestions 是这些组平铺开来的清单。归并没做或没成功时为空，按平铺清单显示 */
  suggestionTopics?: SuggestionTopic[] | null
  /** 归并之前的建议清单；归并没做时为 null */
  suggestionsBeforeConsolidation?: string[] | null
  suggestionsConsolidated?: boolean
  /** 一句说明：已由模型按主题归并：N 条 → M 条；没做成时写原因 */
  suggestionConsolidationNote?: string | null
}

/** 回归建议的一个主题 */
export interface SuggestionTopic {
  topic: string
  suggestions: string[]
}

export interface MergeAnalysisEvent {
  seq: number
  type: string
  payload: Record<string, unknown>
}

export type MergeAnalysisStatus = 'idle' | 'running' | 'waiting_confirm' | 'completed' | 'error'
