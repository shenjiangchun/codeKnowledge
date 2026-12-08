import { test, expect } from '@playwright/test'
import { e2ePassword, E2E_USERNAME } from './helpers/credentials'

/**
 * 认证 E2E（当前契约 — 2026-12-08 按读写语义分级，纯读类业务接口匿名免登录）：
 * - 登录对话框：正确凭据成功、错误口令报错、不存在用户报错；
 * - 纯读业务接口（GET + 严格纯读 POST）匿名可达（200）；
 * - 受保护接口（/api/team/**、/api/settings/**、/api/users/**、带写副作用 GET、写操作）未登录 → 401。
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

    // 错误提示（ElMessage error / 表单错误文案皆可）
    await expect(page.locator('.el-message--error, .el-form-item__error').first()).toBeVisible({ timeout: 10000 })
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

    await expect(page.locator('.el-message--error, .el-form-item__error').first()).toBeVisible({ timeout: 10000 })
    await expect(dialog).toBeVisible()
  })

  test('纯读业务接口匿名可达，受保护接口未登录 → 401', async ({ request }) => {
    // 纯读业务 GET 与严格纯读 POST 匿名免登录可达
    for (const url of [
      'http://localhost:8080/api/v2/workflow/definitions',
      'http://localhost:8080/api/projects/list',
    ]) {
      const resp = await request.get(url)
      expect(resp.status(), `匿名纯读 GET ${url}`).toBe(200)
    }
    const purePost = await request.post('http://localhost:8080/api/prompts/extract-variables', {
      data: { template: 'hello #{name}' },
    })
    expect(purePost.status(), '匿名纯读 POST /api/prompts/extract-variables').toBe(200)

    // 团队/配置/用户管理读、带写副作用 GET、写接口未登录均返回 401
    for (const url of [
      'http://localhost:8080/api/team/projects',
      'http://localhost:8080/api/settings/config',
      'http://localhost:8080/api/users',
      'http://localhost:8080/api/git/commits?path=.',
    ]) {
      const resp = await request.get(url)
      expect(resp.status(), `未登录受保护 GET ${url}`).toBe(401)
    }
    const writeResp = await request.post('http://localhost:8080/api/ram/sessions', {
      data: { rawInput: 'anon-check' },
    })
    expect(writeResp.status(), '未登录写接口 POST /api/ram/sessions').toBe(401)
  })
})
