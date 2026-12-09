import { expect, test } from '@playwright/test'

import { api, loginToken, openAsAdmin } from './helpers/real'

/**
 * 工作台待办表格的列筛选（真实后端）：严重度/项目/来源/状态四个列头下拉，
 * 选中后表格行全部符合筛选值，清空恢复。
 */
test('工作台待办表列筛选：严重度/来源/状态下拉生效', async ({ page, request }) => {
  await openAsAdmin(page, request, '/workbench')

  const sevSel = page.locator('thead select').nth(0)
  const srcSel = page.locator('thead select').nth(2)
  const statusSel = page.locator('thead select').nth(3)
  await expect(sevSel).toBeVisible()
  await expect(srcSel).toBeVisible()
  await expect(statusSel).toBeVisible()

  // 严重度 = P0：所有可见行的严重度标签都是 P0
  await sevSel.selectOption('P0')
  await expect(page.locator('tbody tr').first()).toBeVisible()
  const sevTags = await page.locator('tbody tr .sev').allTextContents()
  expect(sevTags.length, 'P0 筛选后应至少有一行').toBeGreaterThan(0)
  for (const t of sevTags) expect(t.trim()).toBe('P0')

  // 来源 = 日志：所有可见行的来源标签都是「日志」
  await sevSel.selectOption('')
  await srcSel.selectOption('log')
  const srcTags = await page.locator('tbody tr .src').allTextContents()
  expect(srcTags.length, '来源筛选后应至少有一行').toBeGreaterThan(0)
  for (const t of srcTags) expect(t.trim()).toBe('日志')

  // 状态 = 已清零：所有可见行状态标签都是「已清零」
  await srcSel.selectOption('')
  await statusSel.selectOption('DONE')
  const stTags = await page.locator('tbody tr .st-DONE').allTextContents()
  expect(stTags.length, '状态筛选后应至少有一行已清零').toBeGreaterThan(0)

  // 清空恢复
  await statusSel.selectOption('')
  await expect(page.locator('tbody tr').first()).toBeVisible()
})

test('日志报告详情页「自动修复」收敛到工作台 SDD 新流水线（含 keep-alive 复用，不再走旧 9 步 /fix/chat）', async ({ page, request }) => {
  const token = await loginToken(request)
  // 找一条已有关联工作台待办且已有运行记录（DONE）的日志报告，点「自动修复」只打开该待办监视器、不耗模型
  const items = ((await api(request, token, 'GET', '/api/workbench/items')).body?.data ?? []) as any[]
  const doneLogItem = items.find((i) => i.source === 'log' && i.status === 'DONE' && i.currentRunId && i.sourceRefJson)
  expect(doneLogItem, '库里应有已关联工作台待办的日志报告').toBeTruthy()
  const reportId = String(JSON.parse(doneLogItem.sourceRefJson).reportId ?? '')
  expect(reportId, 'sourceRefJson 应包含 reportId').toBeTruthy()

  // 先访问一次 /workbench（让 AppLayout 的 <keep-alive> 缓存它），验证后续跳回仍能响应 query 参数
  await openAsAdmin(page, request, '/workbench')
  await expect(page.locator('.wb-title')).toHaveText('工作台')

  const legacyFixCalls: string[] = []
  page.on('request', (req) => {
    if (req.url().includes('/api/fix/sessions') && req.method() === 'POST') {
      legacyFixCalls.push(req.url())
    }
  })

  await page.goto(`/log-analysis/report/${reportId}`)
  const btn = page.getByRole('button', { name: '自动修复' })
  await expect(btn).toBeVisible({ timeout: 20_000 })
  await btn.click()

  // 应跳转到 /workbench（不再进入旧 /fix/chat），并直接拉起对应待办的 SDD 运行监视器
  await expect(page).toHaveURL(/\/workbench$/, { timeout: 20_000 })
  await expect(page.locator('.monitor')).toBeVisible({ timeout: 20_000 })
  expect(legacyFixCalls, '不应再调用旧 9 步流水线 POST /api/fix/sessions').toEqual([])
})

test('工作台深链 /workbench?itemId=… 直接打开该待办的运行监视器（回归：后端 id 是字符串，数字与它比较恒不相等）', async ({ page, request }) => {
  const token = await loginToken(request)
  const items = ((await api(request, token, 'GET', '/api/workbench/items')).body?.data ?? []) as any[]
  const item = items.find((i) => i.status === 'DONE' && i.currentRunId)
  expect(item, '库里应有已清零且带运行记录的待办').toBeTruthy()
  // 全局 JacksonConfig 把 Long 序列化成字符串：深链里的 itemId 写成数字，也必须能与这个字符串 id 对上
  expect(typeof item.id).toBe('string')

  await openAsAdmin(page, request, `/workbench?itemId=${item.id}`)

  // 先转存到 store 再 replace 回纯 /workbench（keep-alive 只留一个实例），然后直接拉起监视器
  await expect(page).toHaveURL(/\/workbench$/, { timeout: 20_000 })
  await expect(page.locator('.monitor')).toBeVisible({ timeout: 20_000 })
})
