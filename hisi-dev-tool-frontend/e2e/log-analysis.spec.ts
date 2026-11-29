import { test, expect } from '@playwright/test'
import { openAsAdmin, collectPageErrors } from './helpers/session'

/**
 * 日志分析查询页（无算力，只验证渲染与表单元素；真实重析流程由 e2e-real/03 覆盖）。
 */
test.describe('日志分析查询页', () => {
  test('页面加载：查询表单可见', async ({ page, request }) => {
    test.setTimeout(60000)
    const errors = collectPageErrors(page)
    await openAsAdmin(page, request, '/log-analysis')
    await page.waitForTimeout(2000)
    expect(page.url()).toContain('/log-analysis')
    await expect(page.locator('body')).toContainText('日志分析', { timeout: 15000 })
    // 查询按钮（不点击，避免触发真实重析任务）
    const queryButton = page.getByRole('button', { name: /查询|搜索/ }).first()
    await expect(queryButton).toBeVisible({ timeout: 15000 })
    expect(errors).toEqual([])
  })
})
