import { expect, test } from '@playwright/test'

import { api, loginToken, TARGET_PATH, waitFor } from './helpers/real'

/**
 * 修复排队（真实后端）：在途（RUNNING）满员时新运行进入 QUEUED，
 * 槽位空出（这里用中止释放）后按先来后到自动开始；/api/center/running 给出排队位次。
 *
 * 排队语义要 3 条「待处理且没有在途运行」的待办：先聚合，不足 3 条就跳过，
 * 跳过原因会出现在测试报告里（先跑 03-log-analysis 或手工造几条日志即可凑齐）。
 */
const MAX_CONCURRENT = 2

test('在途满员时新运行排队，槽位空出后自动开始', async ({ request }) => {
  const token = await loginToken(request)

  // ── 1) 聚合待办，取本项目下可修复的 NEW 待办 ──
  await api(request, token, 'POST', '/api/workbench/items/sync')
  const items = await api(request, token, 'GET', '/api/workbench/items')
  const fresh = (items.body?.data ?? []).filter(
    (i: any) => i.status === 'NEW' && i.projectPath === TARGET_PATH && !i.currentRunId,
  )
  const need = MAX_CONCURRENT + 1
  test.skip(
    fresh.length < need,
    `只有 ${fresh.length} 条可修复待办，测排队需要 ${need} 条（先跑 03-log-analysis 或手工造几条日志）`,
  )

  const start = (id: number) =>
    api(request, token, 'POST', `/api/workbench/items/id/${id}/autofix`, { pushRequested: false })
  const abort = (id: number) => api(request, token, 'POST', `/api/workbench/runs/${id}/abort`)
  const runStatus = async (id: number) => {
    const r = await api(request, token, 'GET', '/api/workbench/runs')
    return (r.body?.data ?? []).find((x: any) => x.id === id)?.status as string | undefined
  }
  const waitStatus = (id: number, want: string) =>
    waitFor(() => runStatus(id), s => s === want, 10 * 60_000, `运行 #${id} 到达 ${want}`)

  // ── 2) 占满两个执行槽位后启动第三条 → 进入排队 ──
  const first = await start(fresh[0].id)
  const second = await start(fresh[1].id)
  const third = await start(fresh[2].id)
  expect(first.body?.data?.id, '第一条应启动成功').toBeTruthy()
  expect(second.body?.data?.id, '第二条应启动成功').toBeTruthy()
  expect(third.body?.data?.id, '第三条应启动成功（排队也是成功）').toBeTruthy()

  const firstId = first.body.data.id as number
  const secondId = second.body.data.id as number
  const thirdId = third.body.data.id as number
  // 收尾必须执行：断言失败时在途运行会一直占着两个执行槽位，之后发起的修复都会被排队
  try {
    expect(['RUNNING', 'WAITING_CONFIRM']).toContain(await runStatus(firstId))
    expect(['RUNNING', 'WAITING_CONFIRM']).toContain(await runStatus(secondId))
    await waitStatus(thirdId, 'QUEUED')

    // ── 3) 聚合接口给出排队位次 ──
    const center = await api(request, token, 'GET', '/api/center/running')
    const queued = (center.body?.data ?? []).find(
      (x: any) => x.kind === 'fix-run' && x.status === 'QUEUED' && x.id === String(thirdId),
    )
    expect(queued, '/api/center/running 应列出排队中的运行').toBeTruthy()
    expect(queued.progress?.queuePosition, '第一条排队运行位次是 1').toBe(1)

    // ── 4) 中止第一条 → 排水：第三条自动开始 ──
    // 方案出得快的话，排队的那条一被放行就直接进「待确认」，轮询看不到「运行中」——两种都算已开始
    // （2026-12-08 实测：方案 8 秒就绪，只认 RUNNING 会一直等到超时）
    await abort(firstId)
    await waitFor(() => runStatus(thirdId), s => s === 'RUNNING' || s === 'WAITING_CONFIRM',
      10 * 60_000, `运行 #${thirdId} 开始执行`)
  } finally {
    // ── 5) 收尾：中止其余两条，恢复现场 ──
    await abort(secondId)
    await abort(thirdId)
  }
})
