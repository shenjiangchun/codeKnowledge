import type { SourceScanSummary } from '@/types/architectureDiagnosis'

/** 超大类的默认阈值（后端 SourceArchitectureScanner 的常量）；报告里带了 thresholds 就用报告里的 */
export const DEFAULT_OVERSIZED_LINES = 1500
export const DEFAULT_OVERSIZED_METHODS = 60

/** 源码扫描的一句话小结，放在「四层分析」开头；报告里没有这块（旧报告 / 旧快照）时返回空串 */
export function sourceScanLine(summary: SourceScanSummary | undefined): string {
  if (!summary) return ''
  if (!summary.applicable) {
    return '源码扫描不适用（目录不可读，或者不是 Java 仓库）：分层违规、循环依赖、超大类三项没有查。'
  }
  const t = summary.thresholds
  const maxLines = t?.oversizedClassMaxLines ?? DEFAULT_OVERSIZED_LINES
  const maxMethods = t?.oversizedClassMaxMethods ?? DEFAULT_OVERSIZED_METHODS
  const parts = [
    `扫描 ${summary.scannedFiles} 个文件、${summary.classCount} 个类`,
    `控制器直连数据层 ${summary.layerViolationCount} 处（${summary.violatingControllerCount} / ${summary.controllerCount} 个控制器）`,
    `超大类 ${summary.oversizedClassCount} 个（≥ ${maxLines} 行或 ≥ ${maxMethods} 个方法）`,
    `包级循环依赖 ${summary.packageCycleCount} 组、类级循环依赖 ${summary.classCycleCount} 组`,
  ]
  if (summary.parseFailures > 0) {
    parts.push(`${summary.parseFailures} 个文件解析不了，它们的依赖没有计入`)
  }
  return parts.join('；')
}
