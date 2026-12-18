import { describe, expect, it, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import ElementPlus from 'element-plus'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { createWriteDirective } from '@/directives/write'
import ArchitectureDiagnosisView from '../ArchitectureDiagnosisView.vue'

// Mock the API module so report generation / snapshot loading is fully controllable.
const { getReportMock, getSnapshotsMock, getSnapshotReportMock, exportReportMock } = vi.hoisted(() => ({
  getReportMock: vi.fn(),
  getSnapshotsMock: vi.fn(),
  getSnapshotReportMock: vi.fn(),
  exportReportMock: vi.fn()
}))

vi.mock('@/api/architectureDiagnosis', () => ({
  getReport: getReportMock,
  getSnapshots: getSnapshotsMock,
  getSnapshotReport: getSnapshotReportMock,
  exportReport: exportReportMock
}))

function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

function reportOf(healthScore: number, grade: string) {
  return {
    healthScore,
    grade,
    deductions: [],
    issues: [],
    chapters: {
      project: {},
      module: {
        dsm: { modules: ['com.a.Foo', 'com.b.Bar'], cells: [{ sourceIdx: 0, targetIdx: 1, weight: 3 }], level: 'package' }
      },
      class: {
        callGraph: {
          nodes: [
            { className: 'com.a.Foo', packageName: 'com.a' },
            { className: 'com.b.Bar', packageName: 'com.b' }
          ],
          edges: [{ source: 'com.a.Foo', target: 'com.b.Bar', weight: 3 }]
        }
      },
      method: {}
    },
    layerOrder: [],
    projectPaths: [],
    generatedAt: '2026-10-13 10:00:00'
  }
}

function snapshot(id: number, healthScore: number, grade: string) {
  return {
    id,
    scope: '/a',
    healthScore,
    grade,
    highCount: 0,
    mediumCount: 0,
    lowCount: 0,
    createdAt: '2026-10-13 10:00:00'
  }
}

describe('ArchitectureDiagnosisView history snapshot flow', () => {
  let pinia: Pinia

  beforeEach(() => {
    localStorage.clear()
    pinia = createPinia()
    setActivePinia(pinia)
    // 这组用例看的是管理员视角（导出、AI 深度分析页签对成员隐藏）
    useAuthStore(pinia).role = 'ADMIN'
    getReportMock.mockReset()
    getSnapshotsMock.mockReset()
    getSnapshotReportMock.mockReset()
    exportReportMock.mockReset()
    getSnapshotsMock.mockResolvedValue({ snapshots: [], total: 0 })
    ;(URL as any).createObjectURL = vi.fn(() => 'blob:mock')
    ;(URL as any).revokeObjectURL = vi.fn()
  })

  it('entering page shows latest snapshot without auto-generating (refresh flow)', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [snapshot(7, 88, 'B')], total: 1 })
    getSnapshotReportMock.mockResolvedValue(reportOf(88, 'B'))

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    // 进入页面展示最新快照，不触发实时生成
    expect(getReportMock).not.toHaveBeenCalled()
    expect(getSnapshotsMock).toHaveBeenCalledWith('/a')
    expect(getSnapshotReportMock).toHaveBeenCalledWith(7)
    expect(wrapper.find('.score-number').text().trim()).toBe('88')
  })

  it('shows empty state when no snapshot exists and does not auto-generate', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [], total: 0 })

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    expect(getReportMock).not.toHaveBeenCalled()
    expect(getSnapshotReportMock).not.toHaveBeenCalled()
    expect(wrapper.find('.score-number').exists()).toBe(false)
  })

  it('view button loads a historical snapshot into the report area', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({
      snapshots: [snapshot(1, 88, 'B'), snapshot(2, 60, 'C')],
      total: 2
    })
    getSnapshotReportMock.mockImplementation(async (id: number) => {
      return id === 1 ? reportOf(88, 'B') : reportOf(60, 'C')
    })

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    // 进入页面自动展示最新（id=1）
    expect(wrapper.find('.score-number').text().trim()).toBe('88')

    // 点击第二行「查看」→ 展示 id=2 的历史快照
    const viewButtons = wrapper.findAll('button').filter(b => b.text().trim() === '查看')
    expect(viewButtons.length).toBeGreaterThanOrEqual(2)
    await viewButtons[1].trigger('click')
    await flushPromises()

    expect(getSnapshotReportMock).toHaveBeenCalledWith(2)
    expect(wrapper.find('.score-number').text().trim()).toBe('60')
  })

  it('exports the displayed historical snapshot via snapshotId', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [snapshot(7, 88, 'B')], total: 1 })
    getSnapshotReportMock.mockResolvedValue(reportOf(88, 'B'))
    exportReportMock.mockResolvedValue(new Blob(['markdown']))

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    const exportBtn = wrapper.findAll('button').find(b => b.text().includes('导出 Markdown'))!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(exportReportMock).toHaveBeenCalledWith({ snapshotId: 7 })
  })

  it('ignores stale snapshot response when switching projects (race)', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([
      { name: 'A', path: '/a' },
      { name: 'B', path: '/b' }
    ]))
    getSnapshotsMock.mockImplementation(async (scope: string) => {
      return scope === '/a'
        ? { snapshots: [snapshot(1, 88, 'B')], total: 1 }
        : { snapshots: [snapshot(2, 99, 'A')], total: 1 }
    })
    const pending = [] as { promise: Promise<unknown>; resolve: (v: unknown) => void }[]
    getSnapshotReportMock.mockImplementation(() => {
      const d = deferred<unknown>()
      pending.push(d)
      return d.promise
    })

    const store = useAppStore()
    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    store.selectProjects([{ name: 'B', path: '/b' }])
    await flushPromises()
    await nextTick()

    expect(getSnapshotReportMock).toHaveBeenCalledTimes(2)

    // 后发先至：先解析 B（新），再解析 A（旧）
    pending[1].resolve(reportOf(99, 'A'))
    await flushPromises()
    pending[0].resolve(reportOf(11, 'D'))
    await flushPromises()

    expect(wrapper.find('.score-number').text().trim()).toBe('99')
  })

  /** 带源码扫描和新鲜度字段的报告（旧报告没有这些字段） */
  function reportWithSourceScan() {
    const report: Record<string, any> = reportOf(63, 'C')
    report.freshnessSummary = '图谱构建于 2026-11-01 10:00，图谱落后于代码'
    report.staleGraphItemsFiltered = 51
    report.staleGraphExamples = ['com.hisi.old.OldController']
    report.sourceScan = {
      applicable: true, scannedFiles: 120, parseFailures: 1, kotlinFilesSkipped: 0, classCount: 300,
      controllerCount: 40, violatingControllerCount: 12, layerViolationCount: 57,
      oversizedClassCount: 1, packageCycleCount: 1, classCycleCount: 1,
      thresholds: { oversizedClassMaxLines: 1500, oversizedClassMaxMethods: 60 },
    }
    report.chapters.module = { cycles: [], sourcePackageCycles: { items: [{ message: '包级循环依赖：com.a ⇄ com.b', level: 'PACKAGE', size: 2 }] } }
    report.chapters.class = {
      controllerLayerViolations: { items: [
        { className: 'com.a.OrderController', kindLabel: '仓库', dependsOn: 'OrderRepository', viaLabel: '字段', member: 'repo', line: 31 },
      ] },
      oversizedClasses: { items: [{ className: 'com.a.BigService', lines: 2100, methodCount: 80, reasons: ['行数 2100 ≥ 1500', '方法数 80 ≥ 60'] }] },
      sourceClassCycles: { items: [{ message: '类级循环依赖：A ⇄ B', size: 2 }] },
    }
    return report
  }

  it('shows graph freshness, the source-scan line and the three source-scan tables', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [snapshot(7, 63, 'C')], total: 1 })
    getSnapshotReportMock.mockResolvedValue(reportWithSourceScan())

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    // 图谱落后于代码：黄色横幅，写明过滤了多少条
    const banner = wrapper.find('[data-testid="arch-freshness"]')
    expect(banner.exists()).toBe(true)
    // el-alert 的根是 transition，测试环境里被 stub 掉了：配色类名在里层的 .el-alert 上
    expect(banner.find('.el-alert').classes('el-alert--warning')).toBe(true)
    expect(banner.text()).toContain('图谱落后于代码')
    expect(banner.text()).toContain('已过滤 51 条')

    expect(wrapper.find('[data-testid="arch-source-scan"]').text()).toContain('控制器直连数据层 57 处（12 / 40 个控制器）')
    expect(wrapper.find('[data-testid="arch-source-scan"]').text()).toContain('1 个文件解析不了')

    // 图谱没给环 → 源码扫出的包级循环单独列出
    expect(wrapper.find('[data-testid="arch-source-package-cycles"]').text()).toContain('com.a ⇄ com.b')
    const layer = wrapper.find('[data-testid="arch-controller-layer-violations"]').text()
    expect(layer).toContain('OrderController')
    expect(layer).toContain('OrderRepository')
    expect(layer).toContain('字段 repo（第 31 行）')
    const oversized = wrapper.find('[data-testid="arch-oversized-classes"]').text()
    expect(oversized).toContain('BigService')
    expect(oversized).toContain('行数 2100 ≥ 1500；方法数 80 ≥ 60')
    expect(wrapper.find('[data-testid="arch-source-class-cycles"]').text()).toContain('类级循环依赖：A ⇄ B')
  })

  it('does not list source package cycles twice when the graph gave none and the backend merged them', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [snapshot(7, 63, 'C')], total: 1 })
    const report = reportWithSourceScan()
    report.chapters.module.cycles = [{ message: '包级循环依赖：com.a ⇄ com.b', level: 'PACKAGE', size: 2, source: 'source-scan' }]
    getSnapshotReportMock.mockResolvedValue(report)

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    expect(wrapper.find('[data-testid="arch-source-package-cycles"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('包级循环依赖：com.a ⇄ com.b')
  })

  it('old reports without the new fields show no freshness banner and no source-scan block', { timeout: 20000 }, async () => {
    localStorage.setItem('hisi-selected-projects', JSON.stringify([{ name: 'A', path: '/a' }]))
    getSnapshotsMock.mockResolvedValue({ snapshots: [snapshot(7, 88, 'B')], total: 1 })
    getSnapshotReportMock.mockResolvedValue(reportOf(88, 'B'))

    const wrapper = mount(ArchitectureDiagnosisView, { global: { plugins: [ElementPlus, pinia], directives: { write: createWriteDirective(pinia) } } })
    await flushPromises()
    await nextTick()

    expect(wrapper.find('[data-testid="arch-freshness"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="arch-source-scan"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="arch-oversized-classes"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('控制器直连数据层')
  })
})
