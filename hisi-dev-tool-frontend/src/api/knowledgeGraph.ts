import request from '@/utils/request'

export interface KnowledgeGraphStatus {
  projectPath: string
  status: 'not_generated' | 'generated' | 'pending' | 'running' | 'completed' | 'failed'
  methodNodeCount: number
  callRelationCount: number
  entryPointCount: number
  interfaceImplCount: number
  callChainCount: number
  entryCount: number
  // 任务信息
  taskId?: number
  taskStatus?: string
  startTime?: string
  endTime?: string
  costTimeMs?: number
  errorMessage?: string
}

export interface KnowledgeGraphTask {
  id: number
  projectName: string
  projectPath: string
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED'
  startTime?: string
  endTime?: string
  errorMessage?: string
  recordsProcessed?: number
  methodNodeCount?: number
  callRelationCount?: number
  entryPointCount?: number
  callChainCount?: number
  interfaceImplCount?: number
  costTimeMs?: number
  createdAt?: string
  updatedAt?: string
  /** 排队位置（后端实时算）：1 = 正在执行；≥2 = 排队中（前面还有 N-1 个项目）；null = 不在队列 */
  queuePosition?: number | null
  /** 运行中时当前在跑哪个阶段（图谱主体建完后还有向量、架构现状聚合，最终轮 #17）；不是运行中为 null */
  currentStep?: string | null
}

export interface CallerInfo {
  callerId: string
  callerClassName: string
  callerMethodName: string
  callType: string
  callLine: number
  /** 跨服务的直接调用方（隔着机机接口调进来的方法）才有 */
  projectPath?: string
  serviceName?: string
  crossService?: boolean
  /** 弱依赖边的置信度与匹配证据 */
  confidence?: string
  targetService?: string
  evidence?: string
}

export interface RootEntryInfo {
  entryId: string
  entryType: string
  entryKey: string
  /** 开启跨服务后带出：入口所属项目 / 微服务，以及是否来自别的微服务 */
  projectPath?: string
  serviceName?: string
  crossService?: boolean
}

/** /root-entries 合并响应：根入口 + 直接调用方 */
export interface RootEntriesResponse {
  rootEntries: RootEntryInfo[]
  directCallers: CallerInfo[]
  /** 是否沿跨服务弱依赖边反查 */
  crossService?: boolean
  /** 涉及的微服务（去重） */
  services?: string[]
}

export interface EntryPoint {
  nodeId: string
  methodNodeId: string
  entryType: string
  entryKey: string
  entryInfo: string
  projectPath: string
  /** 简要描述（LLM生成） */
  briefDescription?: string
  /** 详细描述（LLM生成） */
  detailedDescription?: string
  /** 服务名（文根聚合） */
  serviceName?: string
}

/** 入口摘要（用于聚合展示） */
export interface EntrySummary {
  entryId: string
  entryType: string
  entryKey: string
  briefDescription?: string
}

/** 服务入口分组 */
export interface ServiceEntryGroup {
  serviceName: string
  entries: EntrySummary[]
  totalCount: number
}

/**
 * DTO 字段 schema —— APM 调试 RequestBody 表单的渲染数据。
 */
export interface DtoField {
  name: string
  type: string
  jsonName?: string | null
  required: boolean
  constraints: string[]
  /** Nested DTO when field type is itself a project class (single object). */
  nested?: DtoSchema | null
  /** Element DTO when field is a collection of project DTOs. */
  itemSchema?: DtoSchema | null
  /** Raw element type string when field is a collection (e.g. "UserDto" for List<UserDto>). */
  itemType?: string | null
  /** True when field is List/Set/Collection/array (any element type). */
  isCollection?: boolean
}

export interface DtoSchema {
  fqn: string
  simpleName: string
  kind: 'class' | 'record' | 'enum'
  fields: DtoField[]
}

export interface MethodNode {
  nodeId: string
  className: string
  methodName: string
  signature: string
  filePath: string
  startLine: number
  endLine: number
  complexity: number
  thrownExceptions: string[]
  caughtExceptions: string[]
  methodBody: string
  projectPath: string
  description?: string
  serviceName?: string
  language?: string
  framework?: string
  packageName?: string
  inDegree?: number
  outDegree?: number
  communityId?: number
  riskScore?: number
}

export interface PageResult<T> {
  items: T[]
  total: number
  page: number
  pageSize: number
}

/** 多仓同名方法/入口消歧：nodeId 精确指定方法；projectPath 收窄到目标仓库。 */
export interface KgScopeOptions {
  nodeId?: string
  projectPath?: string
}

export interface CallChainNode {
  nodeId: string
  callerId: string | null
  depth: number
  callPath: string[]
  className: string
  methodName: string
  signature: string
  filePath: string
  startLine: number
  endLine: number
  complexity: number
  methodBody: string
  thrownExceptions: string[]
  // Runtime fields used by EntryDetail.vue and related KG components
  description?: string
  isNoMatch?: boolean
  bridgeType?: string
  bridgeInfo?: unknown
  /** 跨服务调用链：节点所属项目 / 微服务；external = 目标未解析的占位节点 */
  projectPath?: string | null
  serviceName?: string | null
  nodeType?: string
}

export interface CallChainView {
  entryId: string
  entryType: string
  entryKey: string
  maxDepth: number
  totalNodes: number
  chain: Record<number, CallChainNode[]>
  /** 是否沿跨服务弱依赖边展开，以及展开后涉及的微服务与跨服务边数 */
  crossService?: boolean
  services?: string[]
  remoteEdgeCount?: number
  entryService?: string
}

export interface CallCycleInfo {
  cycleId: string
  cyclePath: string[]
  startNodeId: string
  cycleLength: number
}

// ============================================================
// MyBatis 相关接口定义
// ============================================================

export interface MyBatisMapperNode {
  id: number
  mapperInterface: string
  xmlFilePath: string
  namespace: string
  projectPath: string
}

export interface MyBatisSqlNode {
  id: number
  sqlId: string
  statementType: string
  sqlStatement: string
  parameterType: string | null
  resultType: string | null
  resultMap: string | null
  mapperInterface: string
  methodName: string
  xmlFilePath: string
  projectPath: string
}

export interface MyBatisScanResult {
  success: boolean
  errorMessage: string | null
  mapperCount: number
  sqlCount: number
  errors: string[]
}

// ============================================================
// 图节点/边定义
// ============================================================

export interface GraphNode {
  id: string
  name: string
  className: string
  depth: number
  inCycle: boolean
  callType: string
  signature?: string
  filePath?: string
  startLine?: number
  description?: string
  // 跨层图节点类别：Method / Component / ApiClient / EntryPoint / FrontendRoute；ExternalService = 跨服务目标未解析的占位节点
  nodeType?: string
  // 跨服务调用链：节点所属项目 / 微服务
  projectPath?: string | null
  serviceName?: string | null
  language?: string
  // Runtime fields used by EntryDetail.vue / KG components
  isNoMatch?: boolean
  bridgeType?: string
  bridgeInfo?: unknown
  methodSignature?: string
  methodBody?: string
}

// ============================================================
// 桥接关系接口定义
// ============================================================

export type BridgeType = 'MAPPER' | 'JPA' | 'MQ' | 'FEIGN' | 'HTTP' | 'ASPECT' | 'DIRECT'

export interface BridgeRelation {
  callerId: string
  calleeId: string
  bridgeType: BridgeType
  sqlId?: string
  targetService?: string
  targetEndpoint?: string
  topic?: string
  messageTypes?: string[]
  httpMethod?: string
  httpUri?: string
  feignClient?: string
}

export interface BridgeStats {
  mapperCount: number
  jpaCount: number
  mqCount: number
  feignCount: number
  httpCount: number
  aspectCount: number
  totalBridges: number
}

export interface MapperSqlDetail {
  sqlId: string
  statementType: string
  sqlStatement: string
  parameterType: string | null
  resultType: string | null
  mapperInterface: string
  methodName: string
  xmlFilePath: string
}

export interface FeignCallChain {
  serviceName: string
  url: string
  httpMethod: string
  targetService: string
  targetEndpoint: string
  feignClientClass: string
  methodName: string
}

export interface MQCallChain {
  topic: string
  producerMethod: string
  consumerMethods: string[]
  messageTypes: string[]
}

export interface GraphEdge {
  source: string
  target: string
  callType: string
  callLine: number
  isCycleEdge: boolean
  /** 桥接类型；跨服务弱依赖边恒为 REMOTE */
  bridgeType?: string
  /** 是否是跨服务弱依赖边（CALLS_REMOTE）；此时 callType 是协议 FEIGN / DUBBO / GRPC / HTTP / MQ */
  remote?: boolean
  /** 弱依赖边的目标服务、置信度（EXACT / INFERRED / AMBIGUOUS / UNRESOLVED）与匹配证据 */
  targetService?: string | null
  confidence?: string | null
  evidence?: string | null
}

export interface GitStatus {
  clean: boolean
  isClean?: boolean
  commitHash: string
  branch: string
  hasUncommittedChanges: boolean
  checkError?: string | null
}

export interface CallChainGraphData {
  entryId: string
  entryType: string
  entryKey: string
  maxDepth: number
  totalNodes: number
  nodes: GraphNode[]
  edges: GraphEdge[]
  cycles: CallCycleInfo[]
  cycleCount: number
  nodesInCycle: string[]
  /** DOWNSTREAM（从入口往下）/ UPSTREAM（从某方法往上，节点深度为负） */
  direction?: string
  crossService?: boolean
  /** 图里出现过的微服务 */
  services?: string[]
  remoteEdgeCount?: number
  /** 图太大被预算截断：提示调小深度或换个起点 */
  truncated?: boolean
}

/** 一条跨服务弱依赖边（/cross-service/edges） */
export interface CrossServiceEdge {
  callerId: string
  callerClassName: string
  callerMethodName: string
  callerProject: string
  callerFilePath?: string
  callerStartLine?: number
  calleeId: string
  calleeClassName: string
  calleeMethodName: string
  calleeProject?: string
  calleeFilePath?: string
  calleeStartLine?: number
  /** external = 目标未解析的占位节点 */
  calleeLanguage?: string
  protocol: string
  confidence: string
  targetService?: string | null
  targetEndpoint?: string | null
  callLine?: number
  evidence?: string
}

export const knowledgeGraphApi = {
  // ============================================================
  // 项目与类查询接口 — V2（projectPaths 必填）
  // ============================================================

  getProjects() {
    return request.get<string[]>('/v2/knowledge-graph/projects')
  },

  getClasses(projectPaths: string[], page = 1, pageSize = 50, keyword?: string) {
    return request.get<PageResult<string>>('/v2/knowledge-graph/classes', {
      params: { projectPaths, page, pageSize, keyword }
    })
  },

  // ============================================================
  // 任务管理接口（V1，写操作保持 projectPath）
  // ============================================================

  startGenerateTask(projectPath: string, excludePaths?: string[], generateVector = true, generateArchitecture = true, buildMode = 'reuse') {
    const params: Record<string, string> = { projectPath }
    if (excludePaths && excludePaths.length > 0) {
      params.excludePaths = excludePaths.join(',')
    }
    params.generateVector = String(generateVector)
    params.generateArchitecture = String(generateArchitecture)
    params.buildMode = buildMode
    return request.post<KnowledgeGraphTask>('/knowledge-graph/tasks/generate', null, { params })
  },

  /** 批量入队：多项目排队生成，完整完成一个再做下一个 */
  /** 取消还在排队中(PENDING)的建图任务;正在构建中的不可取消(后端返回 409) */
  cancelQueuedTask(projectPath: string) {
    return request.post('/knowledge-graph/tasks/cancel', null, { params: { projectPath } })
  },

  startGenerateTaskBatch(projectPaths: string[], excludePaths?: string[], generateVector = true, generateArchitecture = true, buildMode = 'reuse') {
    return request.post<KnowledgeGraphTask[]>('/knowledge-graph/tasks/generate-batch', {
      projectPaths,
      excludePaths: excludePaths || undefined,
      generateVector,
      generateArchitecture,
      buildMode
    })
  },

  getTaskStatus(projectPaths?: string[]) {
    const params = projectPaths ? { projectPaths: projectPaths.join(',') } : {}
    return request.get<KnowledgeGraphTask[]>('/knowledge-graph/tasks/status', { params })
  },

  // ============================================================
  // 同步生成接口已删除（后端 POST /knowledge-graph/generate 已移除，
  // 前端无调用方）。生成统一走 startGenerateTask / startGenerateTaskBatch 异步队列。
  // ============================================================

  // ============================================================
  // 状态查询 — V2
  // ============================================================

  getStatus(projectPaths: string[]) {
    return request.get<KnowledgeGraphStatus>('/v2/knowledge-graph/status', {
      params: { projectPaths }
    })
  },

  getBatchStatus(projectPaths: string[]) {
    return request.get<KnowledgeGraphStatus[]>('/v2/knowledge-graph/status/batch', {
      params: { projectPaths }
    })
  },

  // ============================================================
  // 调用链 & 入口查询 — V2
  // ============================================================

  /** 根入口与直接调用方；crossService（默认开）时别的微服务隔着机机接口调进来的也算，带 serviceName / crossService；scope 用于多仓同名方法消歧 */
  getRootEntries(className: string, methodName: string, projectPaths: string[], crossService?: boolean, scope?: KgScopeOptions) {
    const params: Record<string, string | string[] | boolean> = { className, methodName, projectPaths }
    if (crossService !== undefined) params.crossService = crossService
    if (scope?.nodeId) params.nodeId = scope.nodeId
    if (scope?.projectPath) params.projectPath = scope.projectPath
    return request.get<RootEntriesResponse>('/v2/knowledge-graph/root-entries', {
      params
    })
  },

  /** 方法的下游调用链图；crossService（默认开）时沿 CALLS_REMOTE 进到被调服务继续展开；scope 用于多仓同名方法消歧 */
  getCalleesTree(className: string, methodName: string, projectPaths: string[], maxDepth?: number, crossService?: boolean, scope?: KgScopeOptions) {
    const params: Record<string, string | string[] | number | boolean> = { className, methodName, projectPaths }
    if (maxDepth !== undefined) params.maxDepth = maxDepth
    if (crossService !== undefined) params.crossService = crossService
    if (scope?.nodeId) params.nodeId = scope.nodeId
    if (scope?.projectPath) params.projectPath = scope.projectPath
    return request.get<CallChainGraphData>('/v2/knowledge-graph/callees-tree', {
      params
    })
  },

  /** 方法的上游调用链图（节点深度为负）；跨服务时别的微服务的调用方也会带出来 */
  getUpstreamCallChain(nodeId: string, projectPaths: string[], maxDepth?: number, crossService?: boolean) {
    const params: Record<string, string | string[] | number | boolean> = { nodeId, projectPaths }
    if (maxDepth !== undefined) params.maxDepth = maxDepth
    if (crossService !== undefined) params.crossService = crossService
    return request.get<CallChainGraphData>('/v2/knowledge-graph/call-chain/upstream', {
      params
    })
  },

  getEntryTypes(projectPaths: string[]) {
    return request.get<string[]>('/v2/knowledge-graph/entry-types', {
      params: { projectPaths }
    })
  },

  getEntryPoints(projectPaths: string[], entryType?: string, page = 1, pageSize = 50, keyword?: string) {
    return request.get<PageResult<EntryPoint>>('/v2/knowledge-graph/entry-points', {
      params: { projectPaths, entryType, page, pageSize, keyword: keyword || undefined }
    })
  },

  /** 按真实微服务名聚合查询入口点（支持分页与可选类型/关键字过滤） */
  getEntryPointsGrouped(projectPaths: string[], page = 1, pageSize = 20, entryType?: string, keyword?: string) {
    return request.get<PageResult<ServiceEntryGroup>>('/v2/knowledge-graph/entry-points/grouped', {
      params: { projectPaths, page, pageSize, entryType: entryType || undefined, keyword: keyword || undefined }
    })
  },

  /**
   * 解析 DTO 类的字段 schema（用于 APM 调试 RequestBody 表单）
   * 保持 V1 —— 不在图谱总览页面使用
   */
  getTypeSchema(className: string, projectPath: string) {
    return request.get<DtoSchema | null>('/knowledge-graph/type/schema', {
      params: { className, projectPath }
    })
  },

  // ============================================================
  // 调用链查询 — V2
  // ============================================================

  /** 入口的调用链视图；crossService（默认开）时链路里有被调到的别的微服务的方法，节点带 serviceName、边带 remote；projectPath 用于多仓同名入口消歧 */
  getCallChainByKey(entryKey: string, projectPaths: string[], crossService?: boolean, projectPath?: string) {
    const params: Record<string, string | string[] | boolean> = { entryKey, projectPaths }
    if (crossService !== undefined) params.crossService = crossService
    if (projectPath) params.projectPath = projectPath
    return request.get<CallChainView>('/v2/knowledge-graph/call-chain/by-key', {
      params
    })
  },

  getMethodDetail(nodeId: string, projectPaths: string[]) {
    return request.get<MethodNode>('/v2/knowledge-graph/method/detail', {
      params: { nodeId, projectPaths }
    })
  },

  getMethodsByClass(className: string, projectPaths: string[], projectPath?: string) {
    const params: Record<string, string | string[]> = { className, projectPaths }
    if (projectPath) params.projectPath = projectPath
    return request.get<MethodNode[]>('/v2/knowledge-graph/method/by-class', {
      params
    })
  },

  searchMethods(keyword: string, projectPaths: string[], limit = 50) {
    return request.get<MethodNode[]>('/v2/knowledge-graph/method/search', {
      params: { keyword, projectPaths, limit }
    })
  },

  // ============================================================
  // 调用链图数据接口 — V2
  // ============================================================

  getCallChainGraph(
    entryKey: string,
    projectPaths: string[],
    includeCycles?: boolean,
    maxDepth?: number,
    crossService?: boolean,
    projectPath?: string,
  ) {
    const params: Record<string, string | boolean | string[] | number> = { entryKey, projectPaths }
    if (includeCycles !== undefined) {
      params.includeCycles = includeCycles
    }
    if (maxDepth !== undefined) {
      params.maxDepth = maxDepth
    }
    if (crossService !== undefined) {
      params.crossService = crossService
    }
    if (projectPath) {
      params.projectPath = projectPath
    }
    return request.get<CallChainGraphData>('/v2/knowledge-graph/call-chain/graph', {
      params
    })
  },

  // ============================================================
  // 跨服务弱依赖边（CALLS_REMOTE：机机接口出站调用 × 提供方入口的匹配结果）
  // ============================================================

  /** 跨服务边明细；不传 projectPaths = 全部 */
  getCrossServiceEdges(projectPaths?: string[]) {
    return request.get<CrossServiceEdge[]>('/knowledge-graph/cross-service/edges', {
      params: projectPaths && projectPaths.length > 0 ? { projectPaths } : {}
    })
  },

  /** 跨服务边统计：协议 × 置信度 */
  getCrossServiceStats() {
    return request.get<Array<{ protocol: string; confidence: string; count: number }>>(
      '/knowledge-graph/cross-service/stats',
    )
  },

  /**
   * 手动触发一次重算（平时 0 点自动跑、项目建图后局部重连，不需要人工触发）。
   * 传 projectPaths = 聚合项目范围：调用方与提供方都限定在范围内，范围外目标落 UNRESOLVED；
   * 不传 = 全局（旧行为）。
   */
  relinkCrossService(projectPaths?: string[]) {
    return request.post<Record<string, unknown>>('/knowledge-graph/cross-service/relink', null, {
      params: projectPaths && projectPaths.length > 0 ? { projectPaths } : {}
    })
  },

  // ============================================================
  // 前端 → 后端跨层弱依赖边（CALLS_BACKEND：匹配式，不再有「绑定」）
  // ============================================================

  /** 跨层边明细（前端 ApiClient × 后端 EntryPoint，带置信度）；不传 projectPaths = 全部 */
  getFrontendBackendEdges(projectPaths?: string[]) {
    return request.get<Array<Record<string, unknown>>>('/knowledge-graph/frontend-backend/edges', {
      params: projectPaths && projectPaths.length > 0 ? { projectPaths } : {}
    })
  },

  /** 跨层边统计：置信度分布 */
  getFrontendBackendStats() {
    return request.get<Array<{ confidence: string; count: number }>>('/knowledge-graph/frontend-backend/stats')
  },

  /**
   * 手动重算（平时 0 点自动跑、建图后局部重连）。
   * 传 projectPaths = 聚合项目范围：前端调用方与后端入口都限定在范围内，范围外目标落 UNRESOLVED；
   * 不传 = 全局（旧行为）。
   */
  relinkFrontendBackend(projectPaths?: string[]) {
    return request.post<Record<string, unknown>>('/knowledge-graph/frontend-backend/relink', null, {
      params: projectPaths && projectPaths.length > 0 ? { projectPaths } : {}
    })
  },

  /** 服务拓扑：有跨服务弱依赖边时是微服务粒度，否则退回按类名聚合 */
  getServiceTopology(projectPaths: string[]) {
    return request.get<ServiceTopology>('/v2/knowledge-graph/service-topology', {
      params: { projectPaths }
    })
  },

  // ============================================================
  // 桥接关系查询接口 — V2
  // ============================================================

  getBridgeStats(projectPaths: string[]) {
    return request.get<BridgeStats>('/v2/knowledge-graph/bridge-stats', {
      params: { projectPaths }
    })
  },

  getBridgesByType(bridgeType: string, projectPaths: string[]) {
    return request.get<Array<{
      callerClassName: string
      callerMethodName: string
      calleeClassName: string
      calleeMethodName: string
      bridgeType: string
      callLine: number | null
      targetService: string | null
      targetEndpoint: string | null
      sqlId: string | null
    }>>('/v2/knowledge-graph/bridges/by-type', {
      params: { bridgeType, projectPaths }
    })
  },

  // ============================================================
  // Git 状态 — V2
  // ============================================================

  getGitStatus(projectPaths: string[]) {
    return request.get<GitStatus>('/v2/knowledge-graph/git-status', {
      params: { projectPaths }
    })
  },

  // ============================================================
  // 写操作 — V1（保持 projectPath）
  // ============================================================

  /**
   * 增量刷新入队（2026-12-30 统一触发入口）：立即返回 { success, task }，进度由 /tasks/status 轮询。
   * 与 /tasks/generate?buildMode=incremental 走同一条 KG 队列（严格串行、检查点校验、失败隔离）。
   */
  incrementalGenerate(projectPath: string) {
    return request.post<{ success: boolean; task?: KnowledgeGraphTask; error?: string }>(
      '/knowledge-graph/incremental',
      { projectPath },
    )
  },
  /** 同 incrementalGenerate（/refresh 现在也是入队语义，返回 { queued, task }）。 */
  refresh(projectPath: string) {
    return request.post<{ queued: boolean; task?: KnowledgeGraphTask }>('/knowledge-graph/refresh', {
      projectPath
    })
  },

  // ============================================================
  // KG 路径管理接口
  // ============================================================

  /** KG 路径诊断：检查 KG 数据路径与当前配置是否一致 */
  diagnosePaths() {
    return request.get<{
      currentProjectDir: string
      kgProjectPaths: string[]
      totalKgPaths: number
      inconsistentPaths: Array<{
        path: string
        normalized: string
        reason: string
        projectName: string
        expectedPath: string
      }>
      inconsistentCount: number
    }>('/knowledge-graph/admin/paths/diagnosis')
  },

  /** KG 路径迁移：将旧路径更新为当前配置 */
  migratePaths(oldBaseDir: string, dryRun = true) {
    return request.post<{
      oldBaseDir: string
      newBaseDir: string
      dryRun: boolean
      methodCount: number
      entryCount: number
      sqlCount: number
      totalAffected: number
      affectedPaths: string[]
      message: string
    }>('/knowledge-graph/admin/paths/migrate', null, {
      params: { oldBaseDir, dryRun }
    })
  },

  // ==================== Aggregation APIs (Phase 4) ====================
  getDashboard(projectPaths: string[], language?: string) {
    return request.get<DashboardData>('/v2/knowledge-graph/dashboard', { params: { projectPaths, language } })
  },
  getDsm(projectPaths: string[], language?: string, level?: string) {
    return request.get<DsmData>('/v2/knowledge-graph/dsm', { params: { projectPaths, language, level } })
  },
  getDsmDrillDown(projectPaths: string[], modules: string[]) {
    return request.get<DsmData>('/v2/knowledge-graph/dsm/drill-down', { params: { projectPaths, modules } })
  },
  runArchitectureAnalysis(projectPaths: string[]) {
    return request.post<{ results: { projectPath: string; taskId: number; status: string }[] }>('/v2/knowledge-graph/architecture-analysis', null, { params: { projectPaths } })
  },
  getArchAnalysisStatus(projectPaths: string[]) {
    return request.get<ArchAnalysisTask[]>('/v2/knowledge-graph/architecture-analysis/status', { params: { projectPaths } })
  },
  generateTestSuggestions(nodeId: string, projectPaths: string[]) {
    return request.post<{ nodeId: string; testCases: TestSuggestion[] }>('/v2/knowledge-graph/test-suggestions', null, { params: { nodeId, projectPaths } })
  },
  generateRefactorSuggestions(moduleName: string, projectPaths: string[]) {
    return request.post<{ moduleName: string; suggestions: RefactorSuggestion[] }>('/v2/knowledge-graph/refactor-suggestions', null, { params: { moduleName, projectPaths } })
  },
  getPackageCycles(projectPaths: string[]) {
    return request.get<{ cycles: ClassifiedCycle[]; cycleCount: number }>('/v2/knowledge-graph/package-cycles', { params: { projectPaths } })
  },
  getPackageDependencies(projectPaths: string[]) {
    return request.get<PackageDependencyGraph>('/v2/knowledge-graph/package-dependencies', { params: { projectPaths } })
  },
  getClassLayerViolations(projectPaths: string[]) {
    return request.get<{ violations: ClassLayerViolation[] }>('/v2/knowledge-graph/class-layer-violations', { params: { projectPaths } })
  },
  getLayerDomainMatrix(projectPaths: string[]) {
    return request.get<{ classes: LayerDomainClass[] }>('/v2/knowledge-graph/layer-domain-matrix', { params: { projectPaths } })
  },
  getClassEgoNet(projectPaths: string[], packages: string[]) {
    return request.get<ClassEgoNet>('/v2/knowledge-graph/class-ego-net', { params: { projectPaths, packages } })
  },
}

// --- Aggregation Types ---
export interface DashboardData {
  domains: DashboardDomain[]
  interactions: { source: string; target: string; weight: number }[]
  kpis: { totalMethods: number; totalDomains: number; cyclicDependencies: number; layeredViolations: number; avgCoupling: number }
  risks: { severity: string; type: 'cyclic' | 'layered'; source: string; target: string; message: string }[]
  hotspots: HotspotItem[]
}
export interface ModuleDependencyGraph {
  nodes: GraphNode[]
  edges: GraphEdge[]
}
export interface BuildModuleGraphData {
  nodes: BuildModule[]
  edges: { source: string; target: string }[]
}
export interface BuildModule {
  moduleName: string; groupId: string; artifactId: string; version: string; projectPath: string
}
export interface ModuleLayerViolation {
  source: string; target: string; type: string; sourceLayer: string; targetLayer: string; message: string
}
export interface ClassifiedCycle {
  nodes: string[]; level: string; message: string
}
export interface ClassLayerViolation {
  source: string; target: string; sourceRole: string; targetRole: string; message: string
}
export interface ClassDependencyGraph {
  nodes: { className: string; classRole: string; classRoleSource: string; packageName: string }[]
  edges: { source: string; target: string }[]
}
export interface LayerDomainClass {
  className: string; classRole: string; domainName: string
}
export interface ClassEgoNetNode {
  className: string; classRole: string; classRoleSource: string; packageName: string; center: boolean
}
export interface ClassEgoNet {
  nodes: ClassEgoNetNode[]
  edges: { source: string; target: string }[]
}
export interface PackageDependencyGraph {
  nodes: { moduleName: string; layerRole: string; methodCount: number }[]
  edges: { source: string; target: string; weight: number }[]
}
export interface DashboardDomain {
  domainId: string; name: string; confidence: number; methodCount: number; classCount: number
}
export interface ModuleInfo {
  name: string; level: string; methodCount: number; classCount: number; entryPointCount: number
  avgComplexity: number; inDegree: number; outDegree: number; instability: number
  layerRole: string; language: string
}
export interface DsmData { modules: string[]; cells: { sourceIdx: number; targetIdx: number; weight: number }[]; level: string }
export interface HotspotItem {
  filePath: string; commitCount90d: number; complexity: number; riskScore: number; layerRole: string
}
export interface DomainItem { id: string; name: string; confidence: number; methodCount: number; classCount: number }
export interface DomainEdge { source: string; target: string; weight: number }
export interface DomainClass { id: string; className: string; methodCount: number; description?: string }
export interface ArchAnalysisTask {
  id: number
  taskType: string
  projectPath: string
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED'
  progress: number
  totalCount: number
  successCount: number
  failCount: number
  errorMessage?: string
}
export interface ServiceTopology {
  /** microservice = 有跨服务弱依赖边时的微服务粒度（:Service + CALLS_REMOTE）；没有时是按类名聚合的旧口径 */
  level?: string
  services: {
    name: string
    methodCount?: number
    language: string
    framework?: string
    /** 微服务粒度：节点所属项目；目标未解析的占位节点为空 */
    projectPath?: string | null
    placeholder?: boolean
  }[]
  edges: {
    source: string
    target: string
    type: string
    weight: number
    /** 微服务粒度：按置信度的分布 */
    confidence?: Record<string, number>
  }[]
}
export interface BlastRadiusData {
  centerNode: { nodeId: string; className: string; methodName: string; serviceName?: string | null; projectPath?: string | null }
  downstream: { totalAffectedMethods: number; maxDepth: number; crossServiceMethods?: number }
  upstream: { totalCallers: number; maxDepth: number; crossServiceCallers?: number }
  affectedEntryPoints: number
  /** 受影响入口按服务分布 */
  affectedEntryPointsByService?: Record<string, number>
  /** 是否有跨服务波及，以及波及到的服务 */
  crossService?: boolean
  affectedServices?: string[]
  riskSummary: { overallRisk: 'LOW' | 'MEDIUM' | 'HIGH'; reasons: string[] }
}
export interface TestSuggestion {
  scenario: string; type: 'UNIT' | 'INTEGRATION' | 'EXCEPTION' | 'BOUNDARY'; priority: 'HIGH' | 'MEDIUM' | 'LOW'
}
export interface RefactorSuggestion {
  issue: string; direction: string; impact: string; priority: 'HIGH' | 'MEDIUM' | 'LOW'
}
