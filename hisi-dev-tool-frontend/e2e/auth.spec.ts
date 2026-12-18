import { test, expect } from '@playwright/test'
import { e2ePassword, E2E_USERNAME } from './helpers/credentials'

/**
 * 认证 E2E（当前契约）：
 * - 登录对话框：正确凭据成功、错误口令报错、不存在用户报错；
 * - 未登录访问受保护接口 → 401。
 * 串行执行，避免并行 worker 互相干扰 localStorage。
 */
test.describe.configure({ mode: 'serial' })

test.describe('认证', () => {
  test('完整登录流程：对话框提交后显示管理员身份', async ({ page }) => {
    test.setTimeout(60000)
    await page.goto('/')
    await page.waitForLoadState('domcontentloaded')

    // 清除可能残留的登录态
    await page.evaluate(() => localStorage.clear())
    await page.reload()
    await page.waitForLoadState('domcontentloaded')

    // 未登录时登录对话框可能已自动弹出；没弹则点「登录」按钮
    const dialog = page.getByRole('dialog').first()
    // 未登录时对话框会自动弹出；先等它出现，等不到再点「登录」按钮
    try {
      await dialog.waitFor({ state: 'visible', timeout: 8000 })
    } catch {
      await page.locator('button:has-text("登录")').first().click()
    }
    await expect(dialog).toBeVisible({ timeout: 10000 })
    const inputs = dialog.locator('input')
    await inputs.nth(0).fill(E2E_USERNAME)
    await inputs.nth(1).fill(e2ePassword())
    await dialog.locator('button[type="submit"]').first().click()

    await expect(dialog).not.toBeVisible({ timeout: 15000 })
    await expect(page.locator('body')).toContainText(/管理员|root/, { timeout: 10000 })
  })

  test('错误口令：显示错误提示，不进入系统', async ({ page }) => {
    test.setTimeout(60000)
    await page.goto('/')
    await page.evaluate(() => localStorage.clear())
    await page.reload()
    const dialog = page.getByRole('dialog').first()
    // 未登录时对话框会自动弹出；先等它出现，等不到再点「登录」按钮
    try {
      await dialog.waitFor({ state: 'visible', timeout: 8000 })
    } catch {
      await page.locator('button:has-text("登录")').first().click()
    }
    await expect(dialog).toBeVisible({ timeout: 10000 })

    const inputs = dialog.locator('input')
    await inputs.nth(0).fill(E2E_USERNAME)
    await inputs.nth(1).fill('definitely-wrong-password-xyz')
    await dialog.locator('button[type="submit"]').first().click()

    // 错误提示（登录框里的 el-alert / ElMessage error / 表单错误文案皆可；这一轮登录框改成了框内常驻提示）
    await expect(page.locator('[data-testid="login-error"], .el-message--error, .el-form-item__error').first()).toBeVisible({ timeout: 10000 })
    // 对话框仍在（没登录成功）
    await expect(dialog).toBeVisible()
  })

  test('不存在的用户：显示错误提示', async ({ page }) => {
    test.setTimeout(60000)
    await page.goto('/')
    await page.evaluate(() => localStorage.clear())
    await page.reload()
    const dialog = page.getByRole('dialog').first()
    // 未登录时对话框会自动弹出；先等它出现，等不到再点「登录」按钮
    try {
      await dialog.waitFor({ state: 'visible', timeout: 8000 })
    } catch {
      await page.locator('button:has-text("登录")').first().click()
    }
    await expect(dialog).toBeVisible({ timeout: 10000 })

    const inputs = dialog.locator('input')
    await inputs.nth(0).fill('no-such-user-xyz')
    await inputs.nth(1).fill('whatever-123')
    await dialog.locator('button[type="submit"]').first().click()

    await expect(page.locator('[data-testid="login-error"], .el-message--error, .el-form-item__error').first()).toBeVisible({ timeout: 10000 })
    await expect(dialog).toBeVisible()
  })

  test('未登录访问受保护接口 → 401', async ({ request }) => {
    // 实测受保护的读接口：团队项目清单（团队数据一律要登录）。
    // 不要用工作流定义：v6 起分析类的纯读接口对匿名开放，匿名返回 200 是设计如此；
    // KG 的 tasks/status 匿名返回空列表，也不在此断言
    const response = await request.get('http://localhost:8080/api/team/projects')
    expect(response.status()).toBe(401)
  })
})
