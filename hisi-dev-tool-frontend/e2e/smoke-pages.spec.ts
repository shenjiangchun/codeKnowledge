import { test, expect, Page } from '@playwright/test'
import { e2ePassword } from './helpers/credentials'

/**
 * Smoke Tests for HiSi DevTool Pages
 * Tests that each page renders without errors
 *
 * Test ID Convention: SMOKE-XX
 * Pages tested based on AppSidebar.vue and router/index.ts
 */

// Test configuration - run in parallel
test.describe.configure({ mode: 'parallel' })

/**
 * Helper function to perform login
 * Uses root/见 helpers/credentials admin credentials
 */
async function loginAsAdmin(page: Page) {
  await page.goto('/')
  await page.waitForLoadState('domcontentloaded')

  // Check if login dialog appears or if already logged in
  const loginDialog = page.locator('.el-dialog:visible').filter({ hasText: /登录|Login/ })
  const dialogCount = await loginDialog.count()

  if (dialogCount > 0) {
    // Fill login form
    const usernameInput = page.locator('.el-dialog input').first()
    const passwordInput = page.locator('.el-dialog input').nth(1)

    await usernameInput.fill('root')
    await passwordInput.fill(e2ePassword())

    // Submit login
    await page.locator('.el-dialog button[type="submit"], .el-dialog button:has-text("登录")').first().click()

    // Wait for dialog to close
    await expect(loginDialog).not.toBeVisible({ timeout: 15000 })
    await page.waitForTimeout(1000)
  }

  // Verify login success
  const userIndicator = page.locator('.user-dropdown, .username, text=root')
  await expect(userIndicator.first()).toBeVisible({ timeout: 10000 })
}

/**
 * Helper to collect console errors during page load
 */
async function collectConsoleErrors(page: Page): Promise<string[]> {
  const errors: string[] = []
  page.on('console', msg => {
    if (msg.type() === 'error') {
      errors.push(msg.text())
    }
  })
  return errors
}

/**
 * Helper to verify page loaded successfully
 */
async function verifyPageLoad(page: Page, route: string, titlePattern: RegExp | string) {
  await page.goto(route)
  await page.waitForLoadState('networkidle')

  // Verify page title
  await expect(page).toHaveTitle(titlePattern)

  // Verify no critical console errors (filter out favicon and minor warnings)
  const errors = await collectConsoleErrors(page)
  const criticalErrors = errors.filter(e =>
    !e.includes('favicon') &&
    !e.includes('net::ERR_') &&
    !e.includes('404') &&
    !e.includes('Warning:')
  )
  expect(criticalErrors).toHaveLength(0)
}

// =====================================================
// SMOKE-01: Skill Market - 技能市场
// =====================================================
test('SMOKE-01: 技能市场 (Skill Market) loads correctly', async ({ page }) => {
  await loginAsAdmin(page)
  const errors = await collectConsoleErrors(page)

  await page.goto('/skill-market')
  await page.waitForLoadState('networkidle')

  await expect(page).toHaveTitle(/技能市场|HiSi|DevTool/)
  await expect(page.locator('text=/技能市场|Skill Market/i')).toBeVisible({ timeout: 10000 })

  const criticalErrors = errors.filter(e => !e.includes('favicon') && !e.includes('net::ERR_'))
  expect(criticalErrors).toHaveLength(0)
})

// =====================================================
// SMOKE-02: KG Skills Kit - KG Skills套件
// =====================================================
test('SMOKE-02: KG Skills套件 loads correctly', async ({ page }) => {
  await loginAsAdmin(page)
  const errors = await collectConsoleErrors(page)

  await page.goto('/kg-skills-kit')
  await page.waitForLoadState('networkidle')

  await expect(page).toHaveTitle(/KG Skills|HiSi|DevTool/)
  await expect(page.locator('text=/KG Skills|套件/i')).toBeVisible({ timeout: 10000 })

  await loginAsAdmin(page)
  const errors = await collectConsoleErrors(page)

  
  await page.waitForLoadState('networkidle')

  
  

  const criticalErrors = errors.filter(e => !e.includes('favicon') && !e.includes('net::ERR_'))
  expect(criticalErrors).toHaveLength(0)
})