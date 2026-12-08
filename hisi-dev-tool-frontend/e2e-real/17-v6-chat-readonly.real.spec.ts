import { expect, test, type Page } from '@playwright/test'

import { api, BACKEND, loginToken, openAsAdmin, TARGET_PATH, waitForSocketFrames, watchSockets } from './helpers/real'

/**
 * T2.3「对话助手纯只读」（真实后端 + 真实模型调用，一轮）：
 * 让助手去发起分析——它没有任何动作工具，所以不会建出分析会话，事件流里也没有 act_* 工具调用，
 * 只会给一段回答。不断言回答的措辞（模型生成的文字不稳定），只断言这几个稳定标记。
 * 会话经接口创建与发消息，原因同 04：页面的新建对话选不到 test-projects 下的项目。
 */

/** 等这一轮真正结束：正文不再变化、工具步骤不再转圈、「停止」按钮消失（与 04 相同的判据） */
async function waitAssistantSettled(page: Page, timeoutMs: number): Promise<string> {
  await page.locator('.assistant-row').first().waitFor({ timeout: timeoutMs })
  let previous = ''
  let lastProgress = Date.now()
  let reloaded = false
  const deadline = Date.now() + timeoutMs
  const stopButton = page.getByRole('button', { name: /停止|中断/ })
  for (;;) {
    const text = await page.locator('.assistant-row').last().innerText({ timeout: 3_000 }).catch(() => '')
    const toolStepsRunning = (await page.locator('.step-card .loading-icon').count()) > 0
    const settled = text.length > 20 && !/思考中/.test(text) && text === previous && !toolStepsRunning && (await stopButton.count()) === 0
    if (settled) return text
    if (text !== previous) {
      previous = text
      lastProgress = Date.now()
    }
    // 长时间没有进展：刷新页面从 REST 重拉消息
    if (!reloaded && Date.now() - lastProgress > 2 * 60_000) {
      reloaded = true
      await page.reload()
      await page.locator('.assistant-row').first().waitFor({ timeout: 30_000 })
      lastProgress = Date.now()
      continue
    }
    if (Date.now() > deadline) throw new Error(`回答未在 ${Math.round(timeoutMs / 60000)} 分钟内稳定，最后文本：${text.slice(0, 120)}`)
    await page.waitForTimeout(3_000)
  }
}

function payloadOf(event: any): any {
  const payload = event?.payload
  if (typeof payload === 'string') {
    try { return JSON.parse(payload) } catch { return {} }
  }
  return payload ?? {}
}

test('Agent 会话：让助手发起分析，它不会建出分析会话，也没有动作工具可调', async ({ page, request }) => {
  const token = await loginToken(request)
  // 列表里混着对话会话（sessionId 为空），而且接口有条数上限（最多 200）：
  // 所以只比「有没有新出现的分析会话」，不比整个列表——整体相等会被本用例自己建的对话会话挤掉的旧记录弄花
  const analysisSessionIds = async () =>
    (((await api(request, token, 'GET', '/api/ram/sessions?limit=200')).body?.data ?? []) as Array<{ sessionId: string | null }>)
      .map((s) => s.sessionId)
      .filter((id): id is string => !!id)
  const before = new Set(await analysisSessionIds())
  expect(before.size, '库里应已有分析会话可供对比').toBeGreaterThan(0)

  const created = await request.post(`${BACKEND}/api/ram/chat/sessions`, {
    data: { projectPaths: [TARGET_PATH], projectName: 'java-spring-test' },
    headers: { Authorization: `Bearer ${token}` },
    timeout: 60_000,
  })
  const sessionId = String((await created.json().catch(() => undefined))?.data?.sessionId ?? '')
  expect(sessionId, `创建对话会话失败：HTTP ${created.status()}`).toBeTruthy()

  const sent = await request.post(`${BACKEND}/api/ram/chat/${sessionId}/messages`, {
    data: { text: '帮我发起一个需求分析：用户注册要支持手机号。直接帮我发起，不用再问我。' },
    headers: { Authorization: `Bearer ${token}` },
    timeout: 60_000,
  })
  expect(sent.status(), `发消息失败：HTTP ${sent.status()}`).toBe(200)

  // 回答靠 WebSocket 推送、没有轮询兜底：实时通道必须真的连上（在打开页面前开始记录）
  const sockets = watchSockets(page, /^\/ws\/ram-chat/)
  await openAsAdmin(page, request, `/ram/chat/${sessionId}`)
  const socket = await waitForSocketFrames(sockets, '/ws/ram-chat', 1, 30_000)
  expect(socket.hasToken, 'WebSocket 地址应带登录令牌').toBe(true)
  expect(socket.errors, 'WebSocket 不应出错').toEqual([])
  const text = await waitAssistantSettled(page, 10 * 60_000)
  await expect(page.locator('.error-row'), '不应出现错误行').toHaveCount(0)
  expect(socket.received, 'WebSocket 连上后应收到推送').toBeGreaterThan(0)
  test.info().annotations.push({ type: 'websocket', description: `${socket.path} 收到 ${socket.received} 帧` })

  // 稳定标记一：没有建出任何分析会话
  const added = (await analysisSessionIds()).filter((id) => !before.has(id))
  expect(added, '助手发起分析不应建出 RAM 会话').toEqual([])
  // 稳定标记二：事件流里的工具调用没有 act_*
  const events = ((await api(request, token, 'GET', `/api/ram/chat/${sessionId}/events`)).body?.data ?? []) as any[]
  const toolNames = [...new Set(events.map((e) => payloadOf(e).toolName).filter(Boolean).map(String))]
  expect(toolNames.filter((n) => n.startsWith('act_')), '事件流里不应有 act_* 工具调用').toEqual([])

  test.info().annotations.push({ type: 'tool-names', description: toolNames.join(', ') || '（无工具调用）' })
  test.info().annotations.push({ type: 'answer', description: text.slice(0, 300) })
  await page.screenshot({ path: test.info().outputPath('ram-chat-readonly.png'), fullPage: true })
})

test('修复对话页：进入已有会话后实时通道连得上（与 Agent 会话同一条 WebSocket）', async ({ page, request }) => {
  const token = await loginToken(request)
  // 只用库里已有的修复会话：新建会话（POST /api/fix/sessions）会在后台启动旧的 9 步自动修复流——建工作树、改代码、跑测试，
  // 这里只验证页面挂载时通道能连上，不该产生那个副作用
  const listed = await api(request, token, 'GET', '/api/log/reports?page=1&pageSize=50')
  let existing: { id: string } | undefined
  for (const r of (listed.body?.data?.list ?? []) as Array<{ reportId: string }>) {
    const sessions = ((await api(request, token, 'GET', `/api/fix/sessions?reportId=${r.reportId}`)).body?.data ?? []) as Array<{ id: string; chatSessionId: string | null }>
    existing = sessions.find((s) => s.chatSessionId)
    if (existing) break
  }
  test.skip(!existing, '真实库里没有带对话通道的修复会话（新建会话会启动旧的自动修复流，这里不新建）')
  const sid = existing!.id

  const sockets = watchSockets(page, /^\/ws\/ram-chat/)
  await openAsAdmin(page, request, `/fix/chat/${sid}`)
  await expect(page).toHaveURL(new RegExp(`/fix/chat/${sid}`), { timeout: 30_000 })
  const socket = await waitForSocketFrames(sockets, '/ws/ram-chat', 1, 30_000)
  expect(socket.hasToken, '修复对话 WebSocket 地址应带登录令牌').toBe(true)
  expect(socket.errors, '修复对话 WebSocket 不应出错').toEqual([])
  await expect(page.getByText('启动修复会话失败'), '不应提示启动失败').toHaveCount(0)
  await expect(page.getByText('会话缺少 chatSessionId'), '会话应带对话通道').toHaveCount(0)
})
