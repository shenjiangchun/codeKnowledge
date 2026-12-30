import { describe, expect, it, vi } from 'vitest'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'

// main.ts 是应用入口：一执行就 createApp(...).mount('#app')。这里换成记录调用的替身，
// 只看它「怎么装插件」
const { app, use, mount } = vi.hoisted(() => {
  const use = vi.fn()
  const mount = vi.fn()
  const app = { component: vi.fn(), use, directive: vi.fn(), mount }
  return { app, use, mount }
})

vi.mock('vue', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue')>()
  return { ...actual, createApp: vi.fn(() => app) }
})
vi.mock('@/App.vue', () => ({ default: { name: 'App' } }))
vi.mock('@/router', () => ({ default: { name: 'router-stub' } }))
vi.mock('@/stores', () => ({ default: { name: 'pinia-stub' } }))
vi.mock('@/directives/write', () => ({ createWriteDirective: vi.fn(() => ({})) }))
// 2026-12-30 PERF-3：main.ts 改为按需具名导入图标（不再 import *），mock 需要保留真实导出供具名导入解析
vi.mock('@element-plus/icons-vue', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@element-plus/icons-vue')>()
  return { ...actual }
})

describe('应用入口（main.ts）', () => {
  it('Element Plus 全局装的是中文语言包：表格空状态、分页、弹框按钮不再是英文', async () => {
    await import('@/main')

    const elementPlusCall = use.mock.calls.find(([plugin]) => plugin === ElementPlus)
    expect(elementPlusCall).toBeDefined()
    // 装插件时带上 locale，且 locale 就是 zh-cn
    expect(elementPlusCall?.[1]).toEqual({ locale: zhCn })
    expect(zhCn.el.table.emptyText).toBe('暂无数据')
    expect(zhCn.el.pagination.total).toBe('共 {total} 条')
    expect(zhCn.el.messagebox.cancel).toBe('取消')
  })

  it('路由、pinia、写操作指令照常装上，最后挂载', async () => {
    await import('@/main')
    expect(use.mock.calls.map(([plugin]) => plugin)).toEqual([ElementPlus, { name: 'router-stub' }, { name: 'pinia-stub' }])
    expect(app.directive).toHaveBeenCalledWith('write', expect.anything())
    expect(mount).toHaveBeenCalledWith('#app')
  })
})
