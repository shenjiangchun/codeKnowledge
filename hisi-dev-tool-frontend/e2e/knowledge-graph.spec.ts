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
    await expect(page.locator('body')).toContainText('代码图谱', { timeout: 15000 })

    // 前端→后端跨层重算按钮（建图后自动局部重连、0 点全局，这里只做手动兜底）
    await expect(page.getByRole('button', { name: '重算前后端关联' })).toBeVisible({ timeout: 15000 })
    expect(errors).toEqual([])
  })

  test('重算前后端关联：点击后出结果提示', async ({ page, request }) => {
    test.setTimeout(150000)
    await openAsAdmin(page, request, '/knowledge-graph')
    const btn = page.getByRole('button', { name: '重算前后端关联' })
    await expect(btn).toBeVisible({ timeout: 15000 })
    // 数据加载过程中页头按钮会换行、移位：按坐标强点会点到旁边的「术语配置」并弹出对话框盖住整页
    // （图库越大越容易发生）。先等页面请求安静下来，再用带可操作性检查的真实点击——
    // 命中点不是按钮时 Playwright 会自己重试；页面持续重渲染导致真实点击超时的，退回在元素上直接触发
    await page.waitForLoadState('networkidle', { timeout: 10000 }).catch(() => undefined)
    await btn.click({ timeout: 20000 }).catch(() => btn.evaluate(el => (el as HTMLElement).click()))

    // 同步全局重算（几秒到几十秒），完成后前端弹 ElMessage
    await expect(page.locator('.el-message').first()).toBeVisible({ timeout: 90000 })
    const toast = await page.locator('.el-message').first().innerText().catch(() => '')
    const body = await page.evaluate(() => document.body.innerText)
    // 开关关着的环境（连真实图库的演示后端带 XSERVICE_LINK_ENABLED=false）：2026-12-17 起手动重算也被拒，
    // 页面弹出「跨层重算已关闭」的说明，不往图库写边；其余环境必须看到「重算完成」
    if (!`${toast}${body}`.includes('跨层重算已关闭')) {
      expect(`${toast}${body}`).toContain('前后端关联重算完成')
    }
  })
})
