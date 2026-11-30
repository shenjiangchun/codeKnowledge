import { test, expect } from '@playwright/test'
import { openAsAdmin, collectPageErrors } from './helpers/session'

/**
 * 知识图谱页（当前 UI，无算力）：
 * - 页面渲染、图谱状态区可见；
 * - 「重算前后端关联」按钮点击后出现结果提示（CALLS_BACKEND 全局重算，同步返回）。
 */
test.describe('知识图谱页', () => {
  test('页面加载：图谱状态与前后端关联按钮可见', async ({ page, request }) => {
    test.setTimeout(60000)
    const errors = collectPageErrors(page)
    await openAsAdmin(page, request, '/knowledge-graph')
    await expect(page.locator('body')).toContainText('知识图谱', { timeout: 15000 })

    // 前端→后端跨层重算按钮（建图后自动局部重连、0 点全局，这里只做手动兜底）
    await expect(page.getByRole('button', { name: '重算前后端关联' })).toBeVisible({ timeout: 15000 })
    expect(errors).toEqual([])
  })

  test('重算前后端关联：点击后出结果提示', async ({ page, request }) => {
    test.setTimeout(120000)
    await openAsAdmin(page, request, '/knowledge-graph')
    const btn = page.getByRole('button', { name: '重算前后端关联' })
    await expect(btn).toBeVisible({ timeout: 15000 })
    // 页头有任务状态轮询，按钮区域会间歇重渲染导致稳定性检查偶发超时——force 跳过 actionability
    await btn.click({ force: true })

    // 同步全局重算（几秒到几十秒），完成后前端弹 ElMessage
    await expect(page.locator('.el-message').first()).toBeVisible({ timeout: 90000 })
    const body = await page.evaluate(() => document.body.innerText)
    expect(body).toContain('前后端关联重算完成')
  })
})
