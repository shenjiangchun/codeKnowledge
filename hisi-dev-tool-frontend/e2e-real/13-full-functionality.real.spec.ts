import { expect, test } from '@playwright/test'

import { api, loginToken, openAsAdmin, TARGET_PATH, TARGET_ROOT } from './helpers/real'

/**
 * 全量功能扫掠（不打任何模型调用、不消耗算力）：
 * 每个模块都走到真实接口——确定性读路径 / 确定性写路径 / 校验分支 / 浏览器可见性。
 * 需要模型的功能只验证「入口存在 + 校验正确」，例如：
 * - 架构诊断用规则报告（确定性生成，不调模型）；AI 深度分析不触发
 * - 需求分析只读历史会话与导出，不新建会话（新建会触发模型轮次）
 * - 日志分析只读报告与导出，不提交新分析
 * - 合入分析用假 git 仓走 branches/diff（纯 git），不建会话
 */
const FAKE_REPO = 'C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects/empty-repo-check'

test('全量功能接口扫掠（无算力消耗）', async ({ request }) => {
  const token = await loginToken(request)
  const get = (path: string) => api(request, token, 'GET', path)
  const ok = (label: string, r: { status: number; body?: any }) => {
    expect(r.status, `${label} → HTTP ${r.status}`).toBe(200)
    expect(r.body?.code ?? 200, `${label} → 业务码`).toBe(200)
  }

  // ── 1) 架构诊断：规则报告（确定性）+ 快照 ──
  const report = await get(`/api/architecture-diagnosis/report?projectPaths=${encodeURIComponent(TARGET_PATH)}`)
  ok('架构规则报告', report)
  expect(report.body?.data, '规则报告有内容').toBeTruthy()
  const snapshots = await get(`/api/architecture-diagnosis/snapshots?scope=${encodeURIComponent(TARGET_PATH)}&limit=5`)
  ok('健康快照列表', snapshots)

  // ── 2) 日志分析：列表 / 详情 / 状态 / 导出（只读） ──
  const reports = await get('/api/log/reports?page=1&pageSize=5')
  ok('日志报告列表', reports)
  const firstReport = (reports.body?.data?.list ?? [])[0] as any
  if (firstReport?.reportId != null) {
    const status = await get(`/api/v2/log/report/${firstReport.reportId}/status`)
    ok('单报告状态', status)
    if (firstReport.status === 'completed') {
      const detail = await get(`/api/v2/log/report/${firstReport.reportId}`)
      ok('报告详情（已完成）', detail)
      const md = await api(request, token, 'GET', `/api/log/report/${firstReport.reportId}/export/md`)
      expect(md.status, '报告导出 Markdown').toBe(200)
    }
  }

  // ── 3) 知识图谱：项目 / 状态 / 任务（只读） ──
  ok('图谱项目列表', await get('/api/v2/knowledge-graph/projects'))
  ok('图谱状态', await get(`/api/v2/knowledge-graph/status?projectPaths=${encodeURIComponent(TARGET_PATH)}`))
  ok('图谱任务状态', await get('/api/knowledge-graph/tasks/status'))

  // ── 4) 平台管理：项目 / 扫描 / 远端仓库 / 分组 / 术语 / 提示词 / 定时 / 用户（只读） ──
  ok('项目列表', await get('/api/projects/list'))
  ok('扫描本地 git 仓', await get(`/api/projects/scan-git-repos?rootDir=${encodeURIComponent(TARGET_ROOT)}`))
  ok('远端仓库', await get('/api/remote-projects'))
  ok('按应用分组', await get('/api/project-group'))
  ok('按名称分组', await get('/api/project-name-group'))
  ok('术语表', await get(`/api/glossary?projectPath=${encodeURIComponent(TARGET_PATH)}`))
  ok('提示词模板', await get('/api/prompts'))
  ok('图谱定时任务', await get('/api/kg-schedules'))
  ok('成员列表', await get('/api/users'))

  // ── 5) APM：会话 / 测试用例（只读） ──
  ok('APM 会话列表', await get('/api/apm/sessions'))
  ok('APM 测试用例', await get(`/api/apm/test-cases?projectPath=${encodeURIComponent(TARGET_PATH)}`))

  // ── 6) 技能市场（只读） ──
  ok('技能市场列表', await get('/api/skill-market/list'))
  ok('技能项目状态', await get(`/api/skill-market/project-status?projectDir=${encodeURIComponent(TARGET_PATH)}`))

  // ── 7) 需求分析：历史会话 / 详情 / 导出；不存在的会话校验 404（不新建、不调模型） ──
  const ramSessions = await get('/api/ram/sessions?sessionType=DEMAND&limit=5')
  ok('需求会话列表', ramSessions)
  const firstRam = (ramSessions.body?.data ?? [])[0] as any
  if (firstRam?.sessionId) {
    ok('需求会话详情', await get(`/api/ram/sessions/${firstRam.sessionId}`))
    const md = await api(request, token, 'GET', `/api/ram/sessions/${firstRam.sessionId}/export/md`)
    expect(md.status, '需求会话导出 Markdown').toBe(200)
  }
  const ramMissing = await get('/api/ram/sessions/not-exists-handle')
  expect(ramMissing.body?.code ?? ramMissing.status, '不存在的需求会话 404').toBe(404)

  // ── 8) 合入分析：假 git 仓分支与 diff；不存在的会话 confirm 404 ──
  ok('合入分支列表（假仓）', await get(`/api/merge-analysis/branches?projectPath=${encodeURIComponent(FAKE_REPO)}`))
  const diff = await api(request, token, 'POST', '/api/merge-analysis/diff', {
    projectPath: FAKE_REPO, sourceBranch: 'feature-a', targetBranch: 'master',
  })
  ok('合入 diff（假仓，纯 git）', diff)
  expect(diff.body?.data?.totalFiles ?? diff.body?.data?.files?.length ?? 0).toBeGreaterThan(0)
  ok('合入历史列表', await get('/api/merge-analysis/sessions?limit=5'))
  const mergeMissing = await api(request, token, 'POST', '/api/merge-analysis/sessions/not-exists/confirm', { action: 'approve' })
  expect(mergeMissing.body?.code ?? mergeMissing.status, '不存在的合入会话 confirm 404').toBe(404)

  // ── 9) 聚合接口 ──
  ok('待确认中心', await get('/api/center/pending'))
  ok('运行托盘', await get('/api/center/running'))

  // ── 10) 工作台写路径的确定性往返：忽略 → 恢复（不调模型） ──
  const items = await get('/api/workbench/items')
  const victim = ((items.body?.data ?? []) as any[]).find(i => i.status === 'NEW')
  if (victim) {
    const ignored = await api(request, token, 'POST', `/api/workbench/items/id/${victim.id}/ignore`)
    ok('忽略待办', ignored)
    const restored = await api(request, token, 'POST', `/api/workbench/items/id/${victim.id}/restore`)
    ok('恢复待办', restored)
  }
})

test('浏览器侧可见性：工作台徽章、Agent 会话页、无 Claude 终端', async ({ page, request }) => {
  await openAsAdmin(page, request, '/workbench')
  await expect(page.locator('.wb-title'), '工作台页可打开').toHaveText('工作台')
  // 待确认/运行中徽章在全局顶栏(V3 起所有页面可用,工作台页头的重复入口已移除)
  await expect(page.locator('.app-header button', { hasText: '待确认' }), '待确认徽章存在').toBeVisible()
  await expect(page.locator('.app-header button', { hasText: '运行中' }), '运行中徽章存在').toBeVisible()

  // 侧边栏是两级：分组点开才看二级。内置会话页在「智能体与自动化」分组下（导航里叫「会话」，不写 Agent——2026-12-18 叫法统一，见 nav.ts）；
  // Claude 终端没了
  const nav = page.getByRole('navigation', { name: '主导航' })
  await nav.getByRole('button', { name: '智能体与自动化' }).click()
  const sessionLink = nav.getByRole('link', { name: '会话', exact: true })
  await expect(sessionLink, '侧边栏「智能体与自动化」下有「会话」').toBeVisible()
  await expect(sessionLink).toHaveAttribute('href', '/ram/chat')
  await expect(page.locator('body').getByText('Claude 终端')).toHaveCount(0)

  await page.goto('/ram/chat')
  await expect(page.locator('body').getByText(/Agent 会话|新建会话|项目/).first(), 'Agent 会话页可打开').toBeVisible()

  await page.goto('/merge-analysis')
  await expect(page.locator('body').getByText(/合入|历史会话|新建/).first(), '合入分析列表页可打开').toBeVisible()
})
