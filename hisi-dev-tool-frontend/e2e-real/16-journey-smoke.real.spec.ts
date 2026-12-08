import { expect, test, type Page } from '@playwright/test'

import { loginToken, openWithToken, TARGET_PROJECTS } from './helpers/real'

/**
 * 真实栈全路由冒烟（不调模型）：每个页面在真实后端 + 真实库上打得开、没有未捕获异常、没有 5xx / 403，
 * 外加三条进入路径：未登录、没选项目、旧路径重定向。
 * 带角色断言的版本在 15-v6-role-visibility；这里只看「健不健康」。
 */

/** 不需要路径参数就能打开的页面（含只有写操作、仅管理员可进的） */
const ROUTES = [
  '/workbench', '/project', '/knowledge-graph', '/architecture', '/log-analysis', '/apm-debug',
  '/merge-analysis', '/ram', '/ram/status', '/ram/chat', '/fix/chat',
  '/skill-market', '/kg-skills-kit', '/glossary', '/prompt-config', '/settings', '/admin/users',
  '/ram/new', '/ram/status/new', '/merge-analysis/new',
]
/** 旧路径 → 现路径 */
const REDIRECTS: Array<[string, string]> = [
  ['/', '/workbench'],
  ['/call-chain', '/knowledge-graph?tab=methodRef'],
  ['/call-chain/uri-chain', '/knowledge-graph?tab=methodRef'],
  ['/call-chain/method-reference', '/knowledge-graph?tab=methodRef'],
  ['/call-chain/chain', '/knowledge-graph?tab=methodRef'],
]

function watchPage(page: Page): string[] {
  const problems: string[] = []
  page.on('pageerror', (e) => problems.push(`pageerror: ${e.message}`))
  page.on('console', (msg) => {
    if (/Failed to resolve (directive|component)/.test(msg.text())) problems.push(`console: ${msg.text()}`)
  })
  page.on('response', (r) => {
    if (r.status() === 403 || r.status() >= 500) {
      problems.push(`HTTP ${r.status()} ${r.request().method()} ${new URL(r.url()).pathname}`)
    }
  })
  return problems
}

async function settle(page: Page) {
  await page.waitForLoadState('networkidle', { timeout: 20_000 }).catch(() => undefined)
  await page.waitForTimeout(1_500)
}

for (const route of ROUTES) {
  test(`管理员打开 ${route}：无未捕获异常、无 403 / 5xx、页面有内容`, async ({ page, request }) => {
    const token = await loginToken(request)
    const problems = watchPage(page)
    await openWithToken(page, token, route)
    await settle(page)
    expect(problems, '运行期错误').toEqual([])
    const text = (await page.locator('.app-main').innerText()).trim()
    expect(text.length, '页面主体不是空白').toBeGreaterThan(20)
    test.info().annotations.push({ type: 'page', description: text.slice(0, 120).replace(/\s+/g, ' ') })
  })
}

test('旧路径重定向到现路径', async ({ page, request }) => {
  const token = await loginToken(request)
  await openWithToken(page, token, '/workbench')
  for (const [from, to] of REDIRECTS) {
    await page.goto(from)
    await expect(page, `${from} 应落到 ${to}`).toHaveURL((url) => url.pathname + url.search === to, { timeout: 20_000 })
  }
})

test('未登录：纯读业务页免登录可浏览无 401，访问受保护配置页触发 401 并弹出登录框；侧栏没有「用户管理」', async ({ page }) => {
  await page.addInitScript(
    ([projects]) => {
      localStorage.removeItem('hisi-token')
      localStorage.setItem('hisi-selected-projects', JSON.stringify(projects))
    },
    [TARGET_PROJECTS] as const,
  )
  const unauthorized: string[] = []
  page.on('response', (r) => { if (r.status() === 401) unauthorized.push(new URL(r.url()).pathname) })

  // 纯读业务页 /workbench 匿名免登录正常加载，不触发 401、不强弹登录框
  await page.goto('/workbench')
  await settle(page)
  expect(unauthorized, '匿名访问纯读页 /workbench 不应出现 401').toEqual([])
  await expect(page.getByRole('dialog', { name: '登录 / 注册' })).toHaveCount(0)
  await expect(page.locator('.app-sidebar').getByText('用户管理')).toHaveCount(0)
  await expect(page.locator('.app-header').getByRole('button', { name: '登录' }).first()).toBeVisible()

  // 访问需要登录态的系统配置页 /settings 时，受保护接口返回 401 并弹出登录框
  await page.goto('/settings')
  await expect(page.getByRole('dialog', { name: '登录 / 注册' }), '未登录访问受保护页 /settings 应弹出登录框').toBeVisible({ timeout: 20_000 })
  expect(unauthorized.some((p) => p.startsWith('/api/settings/')), `应收到 /api/settings/* 401，实际: ${unauthorized.join(',')}`).toBeTruthy()
})

test('没选项目：代码图谱 / 架构诊断入口导回项目管理并提示', async ({ page, request }) => {
  const token = await loginToken(request)
  await page.addInitScript(
    ([token]) => {
      localStorage.setItem('hisi-token', token as string)
      localStorage.removeItem('hisi-selected-projects')
    },
    [token] as const,
  )
  for (const route of ['/knowledge-graph', '/architecture']) {
    await page.goto(route)
    await expect(page, `${route} 应被导回项目管理`).toHaveURL(/\/project$/, { timeout: 20_000 })
    await expect(page.getByText('请先在项目管理页面选择项目').first()).toBeVisible()
  }
})
