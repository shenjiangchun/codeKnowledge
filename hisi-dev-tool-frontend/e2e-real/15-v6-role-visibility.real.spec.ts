import { expect, test, type Page } from '@playwright/test'

import { api, loginToken, openAsMember, openWithToken, TARGET_PROJECTS } from './helpers/real'

/**
 * v6「成员无法写 … 平台页面按角色隐藏相应操作入口」的页面验收（真实后端 + 真实库，不调模型）。
 *
 * - 成员：每个可读页面上，带 v-write 的入口一个都不可见；页面不报错、没有 403 / 5xx
 *   （出现 403 说明有个「页面自己发出去的写请求」，那就是断点）
 * - 成员：只含写操作的页面（发起分析等）直接输网址也进不去；命令面板、侧栏不出现管理入口
 * - 管理员：同一批页面上没有任何入口被 v-write 误隐藏
 * 成员账号是固定的 E2E 账号（见 helpers/real.ts memberToken）。
 */

/** 成员可以读的页面（不需要具体 id） */
const MEMBER_ROUTES = [
  '/workbench', '/project', '/knowledge-graph', '/architecture', '/log-analysis', '/apm-debug',
  '/merge-analysis', '/ram', '/ram/status', '/ram/chat', '/fix/chat',
  '/skill-market', '/kg-skills-kit', '/glossary', '/prompt-config', '/settings',
]
/** 只有写操作、整页仅管理员可进的页面（路由守卫 requiresAdmin） */
const ADMIN_ONLY_ROUTES = ['/ram/new', '/ram/status/new', '/merge-analysis/new', '/admin/users']

/** 记录页面级错误：未捕获异常、指令解析失败、403 与 5xx */
function watchPage(page: Page): string[] {
  const problems: string[] = []
  page.on('pageerror', (e) => problems.push(`pageerror: ${e.message}`))
  page.on('console', (msg) => {
    // 最后一条：v-write 用在了根节点不是单个元素的组件上（如 el-autocomplete、多根节点的 GitOperations），
    // 指令会被静默忽略——成员照样看得见那个入口，而 [data-write] 计数查不出来（2026-12-08 实测漏了两处）
    if (/Failed to resolve (directive|component)|Runtime directive used on component with non-element root node/.test(msg.text())) {
      problems.push(`console: ${msg.text().slice(0, 300)}`)
    }
  })
  page.on('response', (r) => {
    if (r.status() === 403 || r.status() >= 500) {
      const url = new URL(r.url())
      problems.push(`HTTP ${r.status()} ${r.request().method()} ${url.pathname}`)
    }
  })
  return problems
}

/** 轮询类页面永远到不了 networkidle：等不到就按超时后的固定等待算 */
async function settle(page: Page) {
  await page.waitForLoadState('networkidle', { timeout: 20_000 }).catch(() => undefined)
  await page.waitForTimeout(2_000)
}

/** 页面上当前可见的交互控件文字（留档，供人工复核有没有漏标的写入口） */
function visibleControls(page: Page): Promise<string> {
  return page.$$eval(
    'button, [role="button"], [role="tab"], .el-switch, a.el-dropdown-link, .el-dropdown-menu__item',
    (els) => els
      .filter((e) => {
        const r = e.getBoundingClientRect()
        return r.width > 0 && r.height > 0 && getComputedStyle(e).visibility !== 'hidden'
      })
      .map((e) => (e.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 16))
      .filter(Boolean)
      .join(' | '),
  )
}

/** 被 v-write 指令隐藏掉的入口数（行内 display:none !important） */
function hiddenByDirective(page: Page): Promise<number> {
  return page.$$eval('[data-write]', (els) => els
    .filter((e) => (e as HTMLElement).style.display === 'none' && (e as HTMLElement).style.getPropertyPriority('display') === 'important')
    .length)
}

for (const route of MEMBER_ROUTES) {
  test(`成员 ${route}：写入口不可见，页面无报错`, async ({ page, request }) => {
    const problems = watchPage(page)
    await openAsMember(page, request, route)
    await settle(page)
    await expect(page.locator('[data-write]:visible'), '成员不应看到任何写入口').toHaveCount(0)
    const controls = await visibleControls(page)
    test.info().annotations.push({ type: 'member-visible-controls', description: controls.slice(0, 1800) })
    expect(problems, '运行期错误').toEqual([])
  })
}

test('成员：各页面的具体写入口与「用户管理」入口不可见，读入口照常', async ({ page, request }) => {
  await openAsMember(page, request, '/ram')
  await expect(page.getByRole('button', { name: '创建新分析' }), '需求分析「创建新分析」').toHaveCount(0)

  await page.goto('/merge-analysis')
  await expect(page.getByRole('button', { name: '新建分析' }), '合入分析「新建分析」').toHaveCount(0)

  await page.goto('/ram/chat')
  await expect(page.getByRole('button', { name: '新建对话' }), 'Agent 会话「新建对话」').toHaveCount(0)
  await expect(page.locator('.chat-input'), 'Agent 会话输入框（发消息是写操作）').toHaveCount(0)

  await page.goto('/project')
  await settle(page)
  const select = page.getByRole('button', { name: '选择', exact: true })
  if (await select.count()) {
    await expect(select.first(), '成员仍能「选择」项目').toBeVisible()
  }
  for (const name of ['生成图谱', '提交分析', '克隆项目', '批量生成图谱', '添加远端项目', '项目分组', 'Git 操作']) {
    await expect(page.getByRole('button', { name: new RegExp(name) }), `项目管理「${name}」`).toHaveCount(0)
  }

  await page.goto('/apm-debug')
  await settle(page)
  // 接口地址框回车即发送、用例的增删改都是写操作：成员两个都不该看到
  await expect(page.getByPlaceholder('/api/...'), 'APM 调试的接口地址框（回车即发送）').toHaveCount(0)
  await expect(page.getByRole('button', { name: /发送|保存用例|新增用例|删除/ }), 'APM 调试写入口').toHaveCount(0)

  await page.goto('/workbench')
  await expect(page.getByRole('button', { name: /自动修复|批量自动修复|立即聚合/ }), '工作台写入口').toHaveCount(0)

  await page.goto('/log-analysis')
  await expect(page.getByRole('tab', { name: '日志查询' }), '「日志查询」页签（纯读 POST 已放行成员）').toBeVisible()
  await expect(page.locator('.paste-analyze-card'), '「粘贴堆栈分析」写卡片对成员不可见').toHaveCount(0)
  await expect(page.getByRole('tab', { name: '分析报告' }), '「分析报告」页签照常').toBeVisible()

  await page.goto('/knowledge-graph')
  await expect(page.getByRole('tab', { name: '语义搜索' }), '「语义搜索」页签（纯读 POST 已放行成员）').toBeVisible()
  await expect(page.getByRole('tab', { name: '生成中心' }), '「生成中心」页签仍仅管理员').toHaveCount(0)
  await expect(page.getByRole('tab', { name: '代码理解' }), '「代码理解」页签照常').toBeVisible()
  await expect(page.getByRole('button', { name: /生成向量|全量生成|增量生成|管理分组|术语配置/ }), '图谱页写入口').toHaveCount(0)

  await page.goto('/architecture')
  await expect(page.getByRole('button', { name: '保存快照' }), '架构页「保存快照」（写操作）对成员不可见').toHaveCount(0)
  await expect(page.getByRole('button', { name: '导出 Markdown' }), '架构页「导出 Markdown」（纯读）对成员可见').toBeVisible()

  await page.goto('/settings')
  await expect(page.getByRole('button', { name: '保存' }), '设置页「保存」').toHaveCount(0)

  // 全局：侧栏没有「用户管理」；命令面板不列「新建 …」入口
  await expect(page.locator('.app-sidebar').getByText('用户管理'), '侧栏「用户管理」').toHaveCount(0)
  await page.keyboard.press('Control+k')
  await expect(page.getByRole('dialog', { name: '命令面板' })).toBeVisible()
  const titles = await page.locator('.palette-title').allInnerTexts()
  test.info().annotations.push({ type: 'member-palette', description: titles.join(' | ') })
  expect(titles.filter((t) => /^新建/.test(t)), '命令面板里不应有「新建 …」入口').toEqual([])
  expect(titles, '命令面板里不应有仅管理员的页面').not.toContain('用户管理')
})

test('成员：直接输网址进不了仅管理员的页面', async ({ page, request }) => {
  await openAsMember(page, request, '/workbench')
  await expect(page.locator('.wb-title')).toHaveText('工作台')
  for (const route of ADMIN_ONLY_ROUTES) {
    await page.goto(route)
    await expect(page, `${route} 应被路由守卫挡回`).toHaveURL(/\/workbench$/, { timeout: 20_000 })
  }
  await expect(page.getByText('仅管理员可访问此页面').first(), '挡回时给出提示').toBeVisible()
})

for (const route of [...MEMBER_ROUTES, ...ADMIN_ONLY_ROUTES]) {
  test(`管理员 ${route}：页面无报错，没有被误隐藏的写入口`, async ({ page, request }) => {
    const token = await loginToken(request)
    const problems = watchPage(page)
    await openWithToken(page, token, route)
    await settle(page)
    expect(await hiddenByDirective(page), '管理员不应有被 v-write 隐藏的入口').toBe(0)
    expect(problems, '运行期错误').toEqual([])
    test.info().annotations.push({ type: 'write-controls', description: String(await page.locator('[data-write]').count()) })
  })
}

/** 真实库里已有的会话/报告 id，用来走一遍带参数的详情页 */
async function existingIds(request: import('@playwright/test').APIRequestContext, token: string) {
  const first = async (path: string, ...pick: string[]) => {
    const body = (await api(request, token, 'GET', path)).body?.data
    const list = Array.isArray(body) ? body : body?.list
    let value = pick.length ? pick.reduce((o: any, k) => (o ? o[k] : undefined), list?.[0]) : list?.[0]
    if (value && typeof value === 'object') value = value.sessionId ?? value.id
    return value == null ? null : String(value)
  }
  return {
    report: await first('/api/log/reports?page=1&pageSize=1', 'reportId'),
    demand: await first('/api/ram/sessions?sessionType=DEMAND&limit=1'),
    status: await first('/api/ram/sessions?sessionType=STATUS&limit=1'),
    chat: await first('/api/ram/chat/sessions'),
  }
}

test('带 id 的详情页：成员只读可开、写入口不可见；管理员照常', async ({ page, request }) => {
  const token = await loginToken(request)
  const ids = await existingIds(request, token)
  const routes: Array<[string, string | null]> = [
    ['报告详情', ids.report ? `/log-analysis/report/${ids.report}` : null],
    ['RAM 草稿', ids.demand ? `/ram/draft/${ids.demand}` : null],
    ['RAM 影响图谱', ids.demand ? `/ram/graph/${ids.demand}` : null],
    ['项目现状', ids.status ? `/ram/status/${ids.status}` : null],
    ['Agent 会话', ids.chat ? `/ram/chat/${ids.chat}` : null],
  ]
  test.info().annotations.push({ type: 'ids', description: JSON.stringify(ids) })

  for (const [name, route] of routes) {
    if (!route) { test.info().annotations.push({ type: 'skipped', description: `真实库里没有可用的 ${name}` }); continue }
    const problems = watchPage(page)
    await openAsMember(page, request, route)
    await settle(page)
    await expect(page.locator('[data-write]:visible'), `成员 ${name}`).toHaveCount(0)
    expect(problems, `成员 ${name} 运行期错误`).toEqual([])

    const adminProblems = watchPage(page)
    await openWithToken(page, token, route)
    await settle(page)
    expect(await hiddenByDirective(page), `管理员 ${name} 不应有被隐藏的入口`).toBe(0)
    expect(adminProblems, `管理员 ${name} 运行期错误`).toEqual([])
  }
})

test('匿名免登录浏览真实复杂只读业务页：数据正常加载、无 401/403/5xx、无写入口、不强弹登录窗', async ({ page }) => {
  const anonRoutes = [
    '/workbench', '/project', '/knowledge-graph', '/architecture', '/log-analysis',
    '/merge-analysis', '/ram', '/ram/status', '/skill-market', '/glossary', '/prompt-config',
  ]
  const problems: string[] = []
  page.on('pageerror', (e) => problems.push(`pageerror: ${e.message}`))
  page.on('response', (r) => {
    if (r.status() === 401 || r.status() === 403 || r.status() >= 500) {
      const url = new URL(r.url())
      problems.push(`HTTP ${r.status()} ${r.request().method()} ${url.pathname}`)
    }
  })

  // 彻底清除登录态，仅写入当前选中项目以便项目相关纯读页直接加载真实数据
  await page.goto('/workbench')
  await page.evaluate((projects) => {
    localStorage.clear()
    localStorage.setItem('hisi-selected-projects', JSON.stringify(projects))
  }, TARGET_PROJECTS)

  for (const route of anonRoutes) {
    await page.goto(route)
    await settle(page)
    await expect(page.locator('[data-write]:visible'), `匿名访问 ${route} 不应看到写入口`).toHaveCount(0)
    await expect(page.getByRole('dialog', { name: /登录/ }), `匿名访问 ${route} 不应强制弹出登录框`).toHaveCount(0)
  }

  // 在架构诊断页验证匿名也能读到真实实时报告与导出按钮（纯读），而看不到「保存快照」（写操作）
  await page.goto('/architecture')
  await settle(page)
  await expect(page.getByRole('button', { name: '导出 Markdown' }), '匿名可在架构页导出 Markdown').toBeVisible()
  await expect(page.getByRole('button', { name: '保存快照' }), '匿名不可见保存快照').toHaveCount(0)

  // 匿名访问需要登录的 /settings 仍会触发 401 保护；但上述纯读业务页全程应 0 错误
  expect(problems, '匿名纯读业务页运行期不应出现 401/403/5xx 或脚本异常').toEqual([])
})
