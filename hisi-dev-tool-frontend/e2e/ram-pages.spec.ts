import { test, expect } from '@playwright/test'
import { openAsAdmin, collectPageErrors } from './helpers/session'

/**
 * RAM 需求分析各入口页（无算力，只验证渲染）：
 * 会话列表、输入页、项目现状会话列表/输入页。带参数的会话页由 e2e-real 覆盖。
 */
const RAM_PAGES: Array<{ path: string; marker: string }> = [
  { path: '/ram', marker: '需求分析' },
  { path: '/ram/new', marker: '需求分析' },
  { path: '/ram/status', marker: '项目现状' },
  { path: '/ram/status/new', marker: '项目现状' },
]

test.describe('RAM 页面渲染', () => {
  for (const p of RAM_PAGES) {
    test(`${p.path} 正常渲染`, async ({ page, request }) => {
      test.setTimeout(60000)
      const errors = collectPageErrors(page)
      await openAsAdmin(page, request, p.path)
      await page.waitForTimeout(2000)
      expect(page.url()).toContain(p.path)
      await expect(page.locator('body')).toContainText(p.marker, { timeout: 15000 })
      expect(errors).toEqual([])
    })
  }
})
