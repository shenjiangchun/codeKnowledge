import { expect, test } from '@playwright/test'

import { api, loginToken, TARGET_PATH, waitFor } from './helpers/real'

/**
 * 合入分析结论确认门（真实后端、真实模型调用）：
 * 分析完整跑完停在 WAITING_CONFIRM（HITL_REQ 事件落库），驳回必填反馈并从影响面重跑、
 * 重跑完再次停下等确认，确认后置 DONE；待确认期间 /api/center/pending 能看到这条。
 *
 * 分支用测试夹具自带的 feature-b → master（feature-b 相对 master 有一个真实改动）。
 */
const SESSION_TIMEOUT = 25 * 60_000

test('合入分析停在待确认，驳回带反馈重跑，确认后完成', async ({ request }) => {
  const token = await loginToken(request)

  // ── 1) 分支就绪 ──
  const branches = await api(
    request, token, 'GET', `/api/merge-analysis/branches?projectPath=${encodeURIComponent(TARGET_PATH)}`,
  )
  expect(branches.body?.data ?? [], '夹具仓库应有 feature-b 分支').toContain('feature-b')

  // ── 2) 发起合入分析 ──
  const started = await api(request, token, 'POST', '/api/merge-analysis/sessions', {
    projectPath: TARGET_PATH, sourceBranch: 'feature-b', targetBranch: 'master',
  })
  expect(started.status, '发起合入分析应成功').toBe(200)
  const handle = started.body?.data?.sessionHandle as string
  expect(handle, '响应里应有会话 handle').toBeTruthy()

  const sessionStatus = async () => {
    const s = await api(request, token, 'GET', `/api/merge-analysis/sessions/${handle}`)
    return s.body?.data?.status as string | undefined
  }

  // ── 3) 分析完整跑完 → 停在待确认（不是直接 DONE） ──
  await waitFor(sessionStatus, s => s === 'WAITING_CONFIRM' || s === 'FAILED', SESSION_TIMEOUT, '合入分析跑完')
  expect(await sessionStatus(), '分析完整跑完后应停在待确认').toBe('WAITING_CONFIRM')

  // 终态门事件落库
  const events = await api(request, token, 'GET', `/api/merge-analysis/sessions/${handle}/events`)
  const types = ((events.body?.data ?? []) as any[]).map(e => e.type)
  expect(types, '应有 HITL_REQ 终态门事件').toContain('HITL_REQ')

  // ── 4) 待确认中心能看到这条 ──
  const pending = await api(request, token, 'GET', '/api/center/pending')
  const mergeItem = (pending.body?.data ?? []).find(
    (x: any) => x.kind === 'merge' && x.id === handle,
  )
  expect(mergeItem, '/api/center/pending 应列出合入待确认').toBeTruthy()

  // ── 5) 驳回必填反馈：缺反馈被拒，带反馈后从影响面重跑并再次停下 ──
  const badReject = await api(request, token, 'POST', `/api/merge-analysis/sessions/${handle}/confirm`, { action: 'reject', feedback: '  ' })
  expect(badReject.body?.code ?? badReject.status, '缺反馈的驳回应被拒绝').toBe(400)

  const rejected = await api(request, token, 'POST', `/api/merge-analysis/sessions/${handle}/confirm`, {
    action: 'reject', feedback: '漏了管理端的调用入口，把 AdminUserController 也算进来',
  })
  expect(rejected.body?.data?.accepted, '带反馈的驳回应被受理').toBe(true)
  await waitFor(sessionStatus, s => s === 'WAITING_CONFIRM' || s === 'FAILED', SESSION_TIMEOUT, '驳回后重新分析')
  expect(await sessionStatus(), '重跑完成后应再次停在待确认').toBe('WAITING_CONFIRM')

  // ── 6) 确认 → DONE，可导出 ──
  const approved = await api(request, token, 'POST', `/api/merge-analysis/sessions/${handle}/confirm`, { action: 'approve' })
  expect(approved.body?.data?.accepted, '确认结论应被受理').toBe(true)
  expect(await sessionStatus(), '确认后会话应为 DONE').toBe('DONE')

  const exported = await api(request, token, 'GET', `/api/merge-analysis/sessions/${handle}/export/md`)
  expect(exported.status, '确认后应能导出 Markdown 报告').toBe(200)
})
