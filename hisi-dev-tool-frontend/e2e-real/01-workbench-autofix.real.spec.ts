import { expect, test } from '@playwright/test'

import { api, loginToken, openAsAdmin, TARGET_PATH } from './helpers/real'

/**
 * 技术债看板 + 自动修复 agent 流（真实后端、真实模型调用，被分析的项目是 java-spring-test）。
 *
 * 看板聚合 → 对该项目的待办点「自动修复」→ 流水线出现 → 打开监视器 → 在方案确认门选方案并确认
 * → 跟到终态，断言跑完（DONE）且 8 个阶段全部完成。
 *
 * 待办来自对该项目做过的日志分析（由 03-log-analysis 用例或手工提交：一条指向
 * UserServiceImpl.createUser 的 NullPointerException）。标题是模型/日志生成的、措辞会变，
 * 所以不硬编码标题，按「项目 + 日志来源 + NPE」定位；可用环境变量 WB_ITEM_TITLE 覆盖。
 * 被分析项目要有向量（影响面取证走混合检索），见 helpers/real.ts。
 */
const ITEM_TITLE = process.env.WB_ITEM_TITLE ?? ''
const GATE_TIMEOUT = 25 * 60_000
const RUN_TIMEOUT = 60 * 60_000

test('技术债看板聚合待办，自动修复流在监视器里确认方案并跑到终态', async ({ page, request }) => {
  await openAsAdmin(page, request, '/workbench')

  // ── 看板：总览与待办表 ──
  await expect(page.locator('.wb-title')).toHaveText('工作台')
  await expect(page.locator('.m-stat').first()).toContainText('技术债余额')
  await expect(page.locator('tbody tr').first()).toBeVisible()

  // 本项目的待办在看板上。标题取自异常日志行（如
  // 「NullPointerException：2026-11-27 10:00:00.000 ERROR [http-nio-8081-exec-5] c.example.controller.UserCo…」，
  // 页面会截断），所以用日志行里稳定出现的包名片段定位，不硬编码整条标题
  const TITLE_MARKER = 'c.example.controller.UserCo'
  const projectRows = page.locator('tbody tr', { hasText: TITLE_MARKER })
  const projectCount = await projectRows.count()
  expect(projectCount, '看板上应有被分析项目（java-spring-test）的待办').toBeGreaterThanOrEqual(1)

  const targetRow = ITEM_TITLE
    ? page.locator('tbody tr', { hasText: ITEM_TITLE }).first()
    : projectRows
        // 同一日志行历史重跑会产生多条 DONE 记录：只挑还能发起修复的行（自动修复/重试）
        .filter({ has: page.locator('.c-actions .el-button', { hasText: /自动修复|重试/ }) })
        .first()

  // 待办跑完一次修复就「清零」，之后同一份报告不会再把它打开（聚合不覆盖用户侧状态，页面上也没有重开入口）：
  // 上一次用例跑到 DONE 后，这里会找不到可发起修复的行（2026-12-08 实测）。用恢复接口把这条已清零的待办重新置为待处理。
  // 清零后待办上仍挂着那次运行的 currentRunId（不会置空），恢复后行上重新出现「自动修复」按钮。
  if ((await targetRow.count()) === 0) {
    const token = await loginToken(request)
    const items = ((await api(request, token, 'GET', '/api/workbench/items')).body?.data ?? []) as any[]
    const cleared = items
      .filter((i) => i.projectPath === TARGET_PATH && String(i.title ?? '').includes(TITLE_MARKER) && i.status === 'DONE')
      // 同一日志行有多条已清零记录（每份报告一条）：恢复最近修复过的那条
      .sort((a, b) => Number(b.currentRunId ?? 0) - Number(a.currentRunId ?? 0))[0]
    expect(cleared, '既没有可发起修复的待办，也没有可恢复的已清零待办').toBeTruthy()
    await api(request, token, 'POST', `/api/workbench/items/id/${cleared!.id}/restore`)
    test.info().annotations.push({ type: 'restored-item', description: `已清零的待办 #${cleared!.id} 重新置为待处理` })
    await page.reload()
    await expect(page.locator('tbody tr').first()).toBeVisible()
  }
  await expect(targetRow).toBeVisible()

  // ── 对这条待办点自动修复 ──
  const action = targetRow.locator('.c-actions .el-button').first()
  await expect(action).toHaveText(/自动修复|重试/)
  await action.click()

  // 流水线条出现在底部；点它的条目打开监视器（刚发起时列表还没刷新，这一步以前会让页面崩掉）
  await expect(page.locator('.pipe')).toBeVisible()
  await page.locator('.tile').first().click()
  const monitor = page.locator('.monitor')
  await expect(monitor).toBeVisible()

  // ── 方案确认门 ──
  const confirmBox = monitor.locator('.confirm-box')
  await expect(confirmBox).toBeVisible({ timeout: GATE_TIMEOUT })
  const options = confirmBox.locator('.confirm-option')
  const optionCount = await options.count()
  expect(optionCount, '至少给出一个候选方案').toBeGreaterThan(0)
  await monitor.screenshot({ path: test.info().outputPath('01-proposal.png') })

  // 选第二个方案（没有就选第一个），不推送
  await options.nth(Math.min(1, optionCount - 1)).click()
  await expect(confirmBox.locator('.push-choice input')).not.toBeChecked()
  await confirmBox.getByRole('button', { name: '确认并继续' }).click()
  await expect(confirmBox).toBeHidden()

  // ── 跟到终态 ──
  const statusBadge = monitor.locator('.mo-status')
  await expect(statusBadge).toHaveText(/^(DONE|FAILED|ABORTED)$/, { timeout: RUN_TIMEOUT })
  const finalStatus = (await statusBadge.innerText()).trim()
  await monitor.screenshot({ path: test.info().outputPath('02-final.png') })

  // 运行记录：确认跑的是被分析项目、落在了哪个分支、改了什么
  const runs = await api(request, await loginToken(request), 'GET', '/api/workbench/runs')
  const run = (runs.body?.data ?? []).find((r: { projectPath: string }) => r.projectPath === TARGET_PATH)
  expect(run, '运行记录应指向被分析项目').toBeTruthy()
  test.info().annotations.push(
    { type: 'run', description: `runId=${run.id} status=${run.status} branch=${run.branchName ?? '-'} commit=${run.commitHash ?? '-'} error=${run.errorMessage ?? '-'}` },
    { type: 'worktree', description: String(run.worktreePath ?? '-') },
  )

  expect(finalStatus, `运行应跑完：${run.errorMessage ?? ''}`).toBe('DONE')
  // 8 个阶段全部完成
  await expect(monitor.locator('.mo-tl li')).toHaveCount(8)
  await expect(monitor.locator('.mo-tl li.done')).toHaveCount(8)

  // 验证 E2E 修复前基线对照产物（baseline checkpoint + e2e.comparison + 页面对照表）
  const detail = await api(request, await loginToken(request), 'GET', `/api/workbench/runs/${run.id}`)
  const checkpoints = detail.body?.data?.checkpoints ?? {}
  expect(checkpoints.baseline, '应已采集修复前基线 checkpoint').toBeTruthy()
  expect(Array.isArray(checkpoints.e2e?.comparison), 'E2E 产物应包含基线对照表 comparison').toBe(true)
  expect(checkpoints.e2e?.comparisonSummary, 'E2E 产物应包含基线对照汇总 comparisonSummary').toBeTruthy()
  test.info().annotations.push({
    type: 'e2e-baseline',
    description: `baseline=${checkpoints.baseline?.status ?? '?'} summary=${JSON.stringify(checkpoints.e2e?.comparisonSummary)}`,
  })
  // 点开第 7 个阶段（E2E）确认页面渲染基线对照表
  await monitor.locator('.mo-tl li').nth(6).click()
  await expect(monitor).toContainText('基线对照（修复前 vs 修复后）')
  await monitor.screenshot({ path: test.info().outputPath('03-e2e-baseline.png') })
})
