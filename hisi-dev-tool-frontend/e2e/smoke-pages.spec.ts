import { test, expect } from '@playwright/test'
import { openAsAdmin, collectPageErrors } from './helpers/session'

/**
 * 全页面冒烟：当前路由逐个加载（注入登录态 + 已选项目），
 * 断言页面不再被项目守卫踢回 /project，且没有未捕获异常。
 * 无算力消耗；带参数的会话页（/ram/draft/:sid 等）由 e2e-real 覆盖。
 */
const PAGES: Array<{ path: string; note?: string }> = [
  { path: '/workbench', note: '清零工作台' },
  { path: '/project', note: '分析项目' },
  { path: '/knowledge-graph', note: '知识图谱' },
  { path: '/architecture', note: '架构诊断' },
  { path: '/log-analysis', note: '日志分析' },
  { path: '/apm-debug', note: 'APM 调试' },
  { path: '/merge-analysis', note: '合入分析会话列表' },
  { path: '/merge-analysis/new', note: '合入分析输入页' },
  { path: '/ram', note: '需求分析会话列表' },
  { path: '/ram/new', note: '需求分析输入页' },
  { path: '/ram/status', note: '项目现状会话列表' },
  { path: '/ram/status/new', note: '项目现状输入页' },
  { path: '/skill-market', note: '技能市场' },
  { path: '/kg-skills-kit', note: 'KG Skills 套件' },
  { path: '/glossary', note: '术语配置' },
  { path: '/prompt-config', note: '提示词配置' },
  { path: '/settings', note: '系统设置' },
  { path: '/admin/users', note: '成员账号（管理员）' },
  { path: '/fix/chat', note: '异常修复' },
]

test.describe('全页面冒烟', () => {
  for (const p of PAGES) {
    test(`${p.note}（${p.path}）正常渲染`, async ({ page, request }) => {
      test.setTimeout(60000)
      const errors = collectPageErrors(page)
      await openAsAdmin(page, request, p.path)
      // 等视图挂载与首轮数据请求
      await page.waitForTimeout(2000)

      const url = page.url()
      // 项目守卫把没选项目的页面踢回 /project：断言没有被踢走
      expect(url, `页面应停在 ${p.path}，实际 ${url}`).toContain(p.path)
      // 页面有实际内容（#app 内非空）
      const textLen = await page.evaluate(() => (document.querySelector('#app')?.textContent ?? '').length)
      expect(textLen).toBeGreaterThan(50)
      expect(errors, `页面存在未捕获异常: ${errors.join(' | ')}`).toEqual([])
    })
  }

  test('旧调用链入口 /call-chain 重定向到知识图谱方法引用', async ({ page, request }) => {
    await openAsAdmin(page, request, '/call-chain')
    await expect(page).toHaveURL(/\/knowledge-graph/, { timeout: 15000 })
  })
})
