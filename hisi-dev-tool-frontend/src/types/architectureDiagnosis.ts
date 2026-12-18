/**
 * 架构诊断报告类型定义
 * 与后端 ArchDiagnosisReportService 返回结构一致
 */

export type Severity = 'HIGH' | 'MEDIUM' | 'LOW'
export type Grade = 'A' | 'B' | 'C' | 'D'

/** 扣分明细 */
export interface Deduction {
  source: string
  sourceLevel: string
  severity: Severity
  points: number
  reason: string
}

/** 问题清单项 */
export interface Issue {
  source: string
  sourceLevel: string
  severity: Severity
  message: string
}

/** 方法级热点 */
export interface MethodHotspot {
  nodeId: string
  className: string
  methodName: string
  filePath: string
  complexity: number
  commitCount90d: number
  inDegree: number
  riskScore: number
}

/** 类级度量（上帝类/枢纽类） */
export interface ClassMetric {
  className: string
  methodCount: number
  wmc: number
  avgComplexity: number
  inDegree: number
  outDegree: number
}

/** 类级度量排行结果 */
export interface ClassMetricsResult {
  godClasses: ClassMetric[]
  hubClasses: ClassMetric[]
  thresholds: {
    wmc95: number
    methodCount95: number
    in95: number
    out95: number
  }
}

/** 报告章节 */
export interface ReportChapters {
  project: Record<string, unknown>
  module: Record<string, unknown>
  class: Record<string, unknown>
  method: Record<string, unknown>
}

/** 源码扫描小结：分层违规 / 循环依赖 / 超大类三项直接从源码算，不依赖图谱 */
export interface SourceScanSummary {
  /** 目录可读且是 Java 仓库才是 true；false 时这三项没有查 */
  applicable: boolean
  scannedFiles: number
  parseFailures: number
  kotlinFilesSkipped: number
  classCount: number
  controllerCount: number
  violatingControllerCount: number
  layerViolationCount: number
  oversizedClassCount: number
  packageCycleCount: number
  classCycleCount: number
  thresholds: {
    oversizedClassMaxLines: number
    oversizedClassMaxMethods: number
  }
}

/** 诊断报告 */
export interface DiagnosisReport {
  healthScore: number
  grade: Grade
  deductions: Deduction[]
  issues: Issue[]
  chapters: ReportChapters
  layerOrder: string[]
  projectPaths: string[]
  generatedAt: string
  // ── 以下为后补的字段：旧报告 / 旧快照里没有 ──
  /** 图谱构建于某时 / 某提交 → 代码当前提交；一行文字 */
  freshnessSummary?: string
  /** 键名与项目现状的 freshness 一致（graph_commit / code_commit / stale_classes …） */
  freshness?: Record<string, unknown>
  /** 已过滤的过期图谱条目数（类在当前源码里已经不存在），过滤掉的不计分 */
  staleGraphItemsFiltered?: number
  staleGraphExamples?: string[]
  packageNamesBackfilled?: number
  sourceScan?: SourceScanSummary
  /** 报告开头的几行（后端拼好的） */
  reportHeader?: string[]
}

/** 快照历史项 */
export interface SnapshotItem {
  id: number
  scope: string
  healthScore: number | null
  grade: string | null
  highCount: number | null
  mediumCount: number | null
  lowCount: number | null
  createdAt: string
}

/** 快照历史响应 */
export interface SnapshotHistoryResponse {
  snapshots: SnapshotItem[]
  total: number
}
