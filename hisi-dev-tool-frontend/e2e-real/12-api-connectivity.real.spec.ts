import { expect, test } from '@playwright/test'

import { api, loginToken, TARGET_PATH } from './helpers/real'

/**
 * 接口连通性验证（不打任何模型调用、不消耗算力）：
 * 只确认五项拍板涉及的接口真实存在、能通、校验路径正确。
 * - 修复排队：读接口（summary 含 queued、runs 状态）+ 纯校验写路径（对非等待确认的运行 confirm/resume 应被拒、不存在的运行 abort 应被拒）
 * - 合入分析：branches / diff 走一个「没内容的假 git 仓」（纯 git 操作，不跑分析）；confirm 对不存在会话 404
 * - 内置 Agent 会话：建会话不带 initialQuestion（不触发模型轮次），列表/事件回放/改名/归档
 * - 聚合接口：/api/center/pending + /running 可读
 * - 旧终端路径已移除：/ws/terminal、/api/sessions、/api/workspace-sessions 均 404
 */
const FAKE_REPO = 'C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects/empty-repo-check'

test('五项拍板的接口连通性（无算力消耗）', async ({ request }) => {
  const token = await loginToken(request)

  // ── 1) 工作台读接口 + 排队字段 ──
  const summary = await api(request, token, 'GET', '/api/workbench/summary')
  expect(summary.status, '工作台总览可读').toBe(200)
  expect(summary.body?.data, '总览里有 queued 字段（排队数）').toHaveProperty('queued')

  const items = await api(request, token, 'GET', '/api/workbench/items')
  expect(items.status, '待办列表可读').toBe(200)
  expect(Array.isArray(items.body?.data), '待办是数组').toBeTruthy()

  const runs = await api(request, token, 'GET', '/api/workbench/runs')
  expect(runs.status, '修复运行列表可读').toBe(200)
  const statuses = new Set((runs.body?.data ?? []).map((r: any) => r.status))
  for (const s of ['RUNNING', 'WAITING_CONFIRM', 'QUEUED', 'DONE', 'FAILED', 'ABORTED', 'INTERRUPTED']) {
    // 不要求每种状态都出现，只要求接口本身通了；但状态值必须来自合法集合
    expect([...statuses].filter(x => !['RUNNING', 'WAITING_CONFIRM', 'QUEUED', 'DONE', 'FAILED', 'ABORTED', 'INTERRUPTED'].includes(x)))
      .toEqual([])
    void s
  }

  const sync = await api(request, token, 'POST', '/api/workbench/items/sync')
  expect(sync.status, '待办聚合可触发（纯 DB 聚合，不调模型）').toBe(200)

  // ── 2) 修复运行的纯校验路径（不打模型） ──
  const doneRun = (runs.body?.data ?? []).find((r: any) => r.status === 'DONE')
  if (doneRun) {
    const confirmNonWaiting = await api(request, token, 'POST', `/api/workbench/runs/${doneRun.id}/confirm`, { optionId: 'A', pushRequested: false })
    expect(confirmNonWaiting.status, '对非等待确认的运行 confirm 应到校验分支').toBe(200)
    expect(confirmNonWaiting.body?.code, 'confirm 校验拒绝（409 是工作台写接口的固定校验码）').toBe(409)
    const resumeNonResumable = await api(request, token, 'POST', `/api/workbench/runs/${doneRun.id}/resume`)
    expect(resumeNonResumable.body?.code ?? resumeNonResumable.status, 'resume 校验拒绝').toBe(409)
  }
  const abortMissing = await api(request, token, 'POST', '/api/workbench/runs/999999999/abort')
  expect(abortMissing.body?.code, '不存在的运行 abort 被校验拒绝（409 是工作台写接口的固定校验码）').toBe(409)

  // ── 3) 合入分析：假 git 仓的分支与 diff（纯 git，不跑分析） ──
  const branches = await api(request, token, 'GET', `/api/merge-analysis/branches?projectPath=${encodeURIComponent(FAKE_REPO)}`)
  expect(branches.status, '分支列表可读').toBe(200)
  expect(branches.body?.data ?? [], '假仓应有两个分支').toEqual(expect.arrayContaining(['master', 'feature-a']))

  const diff = await api(request, token, 'POST', '/api/merge-analysis/diff', {
    projectPath: FAKE_REPO, sourceBranch: 'feature-a', targetBranch: 'master',
  })
  expect(diff.status, 'diff 提取可走通（纯 git diff）').toBe(200)
  expect(diff.body?.data?.totalFiles ?? diff.body?.data?.files?.length ?? 0).toBeGreaterThan(0)

  const mergeSessions = await api(request, token, 'GET', '/api/merge-analysis/sessions?limit=5')
  expect(mergeSessions.status, '合入历史列表可读').toBe(200)

  const confirmUnknown = await api(request, token, 'POST', '/api/merge-analysis/sessions/not-exists/confirm', { action: 'approve' })
  expect(confirmUnknown.body?.code ?? confirmUnknown.status, 'confirm 对不存在会话 404').toBe(404)

  // ── 4) 内置 Agent 会话：建会话（不带 initialQuestion，不触发模型轮次）→ 回放 → 改名 → 归档 ──
  const created = await api(request, token, 'POST', '/api/ram/chat/sessions', {
    projectPaths: [TARGET_PATH], projectName: 'java-spring-test',
  })
  expect(created.status, '创建会话可通').toBe(200)
  const sid = created.body?.data?.sessionId
  expect(typeof sid, '会话有 id').toBe('string')

  const list = await api(request, token, 'GET', '/api/ram/chat/sessions')
  expect(list.status, '会话列表可读').toBe(200)
  expect((list.body?.data ?? []).map((s: any) => s.sessionId), '新建的会话在列表里').toContain(sid)

  const events = await api(request, token, 'GET', `/api/ram/chat/${sid}/events`)
  expect(events.status, '事件回放可读（新会话为空列表）').toBe(200)
  expect(Array.isArray(events.body?.data), '事件是数组').toBeTruthy()

  const renamed = await api(request, token, 'PATCH', `/api/ram/chat/${sid}/title`, { title: '连通性验证会话' })
  expect(renamed.status, '会话改名可通').toBe(200)

  const deleted = await api(request, token, 'DELETE', `/api/ram/chat/${sid}`)
  expect(deleted.status, '会话归档可通').toBe(200)

  // ── 5) 聚合接口 ──
  const pending = await api(request, token, 'GET', '/api/center/pending')
  expect(pending.status, '待确认中心可读').toBe(200)
  expect(Array.isArray(pending.body?.data), '待确认是数组').toBeTruthy()
  const running = await api(request, token, 'GET', '/api/center/running')
  expect(running.status, '运行托盘可读').toBe(200)
  expect(Array.isArray(running.body?.data), '运行中是数组').toBeTruthy()

  // ── 6) 旧终端路径已移除 ──
  // 纯读 GET 匿名直达路由 → 404；写方法 POST 仍先被权限闸拦成 401；带登录态 GET 同样 404
  for (const gone of ['/ws/terminal', '/api/sessions', '/api/workspace-sessions']) {
    const anonGet = await request.fetch(`http://localhost:8080${gone}`)
    expect(anonGet.status(), `${gone} 匿名 GET 应为 404（旧路径已移除）`).toBe(404)
    const anonPost = await request.fetch(`http://localhost:8080${gone}`, { method: 'POST' })
    expect(anonPost.status(), `${gone} 匿名 POST 应为 401（写操作先过权限闸）`).toBe(401)
    const resp = await api(request, token, 'GET', gone)
    expect(resp.status, `${gone} 已登录 GET 应为 404`).toBe(404)
  }
})
