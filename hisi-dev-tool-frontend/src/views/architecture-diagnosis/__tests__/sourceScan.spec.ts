import { describe, expect, it } from 'vitest'
import type { SourceScanSummary } from '@/types/architectureDiagnosis'
import { sourceScanLine } from '../sourceScan'

const summary = (over: Partial<SourceScanSummary> = {}): SourceScanSummary => ({
  applicable: true,
  scannedFiles: 120,
  parseFailures: 0,
  kotlinFilesSkipped: 0,
  classCount: 300,
  controllerCount: 40,
  violatingControllerCount: 12,
  layerViolationCount: 57,
  oversizedClassCount: 4,
  packageCycleCount: 2,
  classCycleCount: 7,
  thresholds: { oversizedClassMaxLines: 1500, oversizedClassMaxMethods: 60 },
  ...over,
})

describe('sourceScanLine', () => {
  it('旧报告没有这一块时不出小结', () => {
    expect(sourceScanLine(undefined)).toBe('')
  })

  it('正常情形把四项计数都写出来', () => {
    expect(sourceScanLine(summary())).toBe(
      '扫描 120 个文件、300 个类；控制器直连数据层 57 处（12 / 40 个控制器）；超大类 4 个（≥ 1500 行或 ≥ 60 个方法）；'
      + '包级循环依赖 2 组、类级循环依赖 7 组',
    )
  })

  it('有解析不了的文件时补一句', () => {
    expect(sourceScanLine(summary({ parseFailures: 3 }))).toContain('；3 个文件解析不了，它们的依赖没有计入')
    expect(sourceScanLine(summary())).not.toContain('解析不了')
  })

  it('源码扫描不适用时如实说这三项没有查', () => {
    expect(sourceScanLine(summary({ applicable: false }))).toBe(
      '源码扫描不适用（目录不可读，或者不是 Java 仓库）：分层违规、循环依赖、超大类三项没有查。',
    )
  })

  it('报告没带阈值时用默认值', () => {
    const line = sourceScanLine({ ...summary(), thresholds: undefined as never })
    expect(line).toContain('≥ 1500 行或 ≥ 60 个方法')
  })
})
