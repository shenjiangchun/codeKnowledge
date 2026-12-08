import { existsSync, readdirSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'

import { expect, test } from '@playwright/test'

import { api, loginToken, openAsAdmin, TARGET_NAME, TARGET_PATH } from './helpers/real'

function listJsonFiles(dir: string): string[] {
  return existsSync(dir) ? readdirSync(dir).filter((f) => f.endsWith('.json')).sort() : []
}

/**
 * 架构诊断 agent 流（真实后端、真实模型调用）：对 java-spring-test 先生成实时诊断报告，再跑 AI 深度分析，
 * 断言深度分析跑完并给出结构化结果（问题卡片含标题/根因/建议，或明确给出「未发现问题」）；
 * 并断言深度分析不再往被分析项目写入临时证据包（改落工具数据目录 ~/.hisi-devtool/arch-evidence/），
 * 项目 Git 状态保持「无未提交的更改」。
 *
 * 被分析项目换成有向量的 java-spring-test（v4.0 后端 0 向量，见 helpers/real.ts）。
 */
test('架构诊断：对 java-spring-test 生成实时报告并完成 AI 深度分析', async ({ page, request }) => {
  const projectArchiveDir = join(TARGET_PATH, '.hisi-devtool', 'arch-evidence')
  const toolArchiveDir = join(homedir(), '.hisi-devtool', 'arch-evidence')
  const projectArchivesBefore = listJsonFiles(projectArchiveDir)
  const toolArchivesBefore = new Set(listJsonFiles(toolArchiveDir))

  await openAsAdmin(page, request, '/architecture')

  // 选中被分析项目（按完整名称精确匹配）
  await page.locator('.control-card .el-select').first().click()
  await page.getByRole('option', { name: TARGET_NAME, exact: true }).click()

  // 实时诊断报告（规则与图谱统计，不走模型）
  await page.getByRole('button', { name: /生成报告|刷新报告/ }).click()
  await expect(page.locator('.health-score')).toBeVisible({ timeout: 10 * 60_000 })
  await expect(page.locator('.issues-card')).toBeVisible()

  // AI 深度分析（agent 流：取证 → ReAct 查证 → 报告）
  await page.getByRole('button', { name: 'AI 深度分析' }).click()
  const panel = page.locator('.ai-deep-analysis')
  await expect(panel).toBeVisible()

  // 深度分析进行中会逐段渲染：等两节点都完成，且问题数量 10 秒内不再变化
  const doneTags = panel.locator('.node-tag, .el-tag').filter({ hasText: /^完成$/ })
  await expect(doneTags.first()).toBeVisible({ timeout: 40 * 60_000 })
  let previous = -1
  for (let i = 0; i < 90; i++) {
    const count = await panel.locator('.issue-card').count()
    const running = await panel.locator('.el-tag').filter({ hasText: /^运行中$/ }).count()
    if (running === 0 && count === previous) break
    previous = count
    await page.waitForTimeout(10_000)
  }

  const issues = panel.locator('.issue-card')
  const count = await issues.count()
  test.info().annotations.push({ type: 'issues', description: `深度分析给出 ${count} 个问题` })
  if (count > 0) {
    await expect(issues.first().locator('.issue-title')).not.toBeEmpty()
    await expect(panel).toContainText('根因')
    await expect(panel).toContainText('建议')
  } else {
    // 0 个问题时必须是分析给出的明确结论，而不是面板空着或中途失败
    await expect(panel).not.toContainText('失败')
    await expect(panel.locator('.markdown-content, .report-section').first()).toBeVisible()
  }
  await page.screenshot({ path: test.info().outputPath('architecture-deep-analysis.png'), fullPage: true })

  // 深度分析的临时证据包现在落盘在工具数据目录 ~/.hisi-devtool/arch-evidence/，绝不再往被分析项目目录写文件；
  // 同时验证被分析项目的 Git 状态保持「无未提交的更改」
  const projectArchivesAfter = listJsonFiles(projectArchiveDir)
  const newToolArchives = listJsonFiles(toolArchiveDir).filter((f) => !toolArchivesBefore.has(f))
  expect(projectArchivesAfter, '深度分析不应往被分析项目 .hisi-devtool/arch-evidence/ 新增文件').toEqual(projectArchivesBefore)
  expect(newToolArchives.length, '临时证据包应写入工具数据目录 ~/.hisi-devtool/arch-evidence/').toBeGreaterThanOrEqual(1)
  const gitStatus = await api(request, await loginToken(request), 'GET',
    `/api/knowledge-graph/git-status?projectPath=${encodeURIComponent(TARGET_PATH)}`)
  expect(gitStatus.status, '读取项目 Git 状态').toBe(200)
  expect(gitStatus.body?.hasUncommittedChanges, '项目应无未提交的更改').toBe(false)
  test.info().annotations.push({
    type: 'git-status',
    description: `工具目录新增归档=${newToolArchives.join(',')}；项目目录未新增；hasUncommittedChanges=${gitStatus.body?.hasUncommittedChanges}`,
  })
  // 这次深度分析的会话 id 记进注解：08（回放历史）要用环境变量 ARCH_HISTORY_HANDLE 指向一条已完成的会话，从这里取。
  // 注意它是 v2 工作流会话的 handle（完整 UUID），不是证据包归档文件名里那个 agent 会话 id（arch-xxxxxxxx-xxx）
  const historyHandle = await page.evaluate(
    (project) => localStorage.getItem(`arch-deep-analysis-session:${project}`), TARGET_PATH)
  test.info().annotations.push({ type: 'arch-history-handle', description: String(historyHandle ?? '（页面没有记录会话 id）') })
})
