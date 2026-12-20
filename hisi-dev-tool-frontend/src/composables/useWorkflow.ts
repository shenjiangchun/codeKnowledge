/**
 * Generic workflow composable — manages SSE lifecycle, event processing,
 * and state machine for any workflow type.
 *
 * Design: REST authoritative + SSE incremental (proven by StatusPage fix).
 */
import { ref, onUnmounted } from 'vue'
import type {
  WorkflowStatus,
  WorkflowEvent,
  WorkflowCostSnapshot,
  ClarifySchema,
  HitlSchema,
} from '@/types/workflow'
import {
  startWorkflow,
  getWorkflowStatus,
  getWorkflowReport,
  getWorkflowEvents,
  workflowStreamUrl,
  submitWorkflowClarify as apiSubmitClarify,
  submitWorkflowConfirm as apiSubmitConfirm,
  rerunWorkflowFromNode,
  abortWorkflow as apiAbort,
} from '@/api/workflow'
import { mintSseTicket, ticketPathOf, withTicket } from '@/api/sse-ticket'

export interface UseWorkflowOptions {
  workflowType: string
  /** Custom event handler for workflow-specific events (e.g. CHECKPOINT → markdown) */
  onEvent?: (evt: WorkflowEvent) => void
}

export interface UseWorkflowReturn {
  sessionId: import('vue').Ref<string | null>
  events: import('vue').Ref<WorkflowEvent[]>
  status: import('vue').Ref<WorkflowStatus>
  report: import('vue').Ref<Record<string, unknown> | null>
  cost: import('vue').Ref<WorkflowCostSnapshot>
  clarifyQuestions: import('vue').Ref<ClarifySchema | null>
  hitlSchema: import('vue').Ref<HitlSchema | null>

  start: (input: Record<string, unknown>) => Promise<string>
  rejoin: (sid: string, afterSeq?: number) => Promise<void>
  submitClarify: (answers: Record<string, unknown>) => Promise<void>
  submitConfirm: (action: 'approve' | 'reject', feedback?: string) => Promise<void>
  rerunFrom: (nodeName: string) => Promise<void>
  abort: () => Promise<void>
  disconnect: () => void
}

export function useWorkflow(options: UseWorkflowOptions): UseWorkflowReturn {
  // ──────────────────── State ────────────────────
  const sessionId = ref<string | null>(null)
  const events = ref<WorkflowEvent[]>([])
  const status = ref<WorkflowStatus>('idle')
  const report = ref<Record<string, unknown> | null>(null)
  const cost = ref<WorkflowCostSnapshot>({ tokens: 0, usd: 0 })
  const clarifyQuestions = ref<ClarifySchema | null>(null)
  const hitlSchema = ref<HitlSchema | null>(null)

  let lastSeq = 0
  let source: EventSource | null = null
  /** 流被服务端关掉后重新对账的退避：连续被关的次数越多等得越久（每收到一条事件清零） */
  let closeAttempts = 0
  let reopenTimer: ReturnType<typeof setTimeout> | null = null
  /** 每次 tearDown 加一：进行中的对账据此知道流已经被主动断开或换成了别的运行 */
  let streamEpoch = 0

  // ──────────────────── Start ────────────────────
  async function start(input: Record<string, unknown>): Promise<string> {
    // 每次 start 都是全新 session：断开旧 SSE、清零 lastSeq 与累积状态。
    // 否则二次 start（如「重新分析」）会沿用旧 lastSeq，新 session 事件
    // 从 seq=1 起，被 `evt.seq <= lastSeq` 全部去重丢弃，进度/工具输出不可见。
    tearDown()
    lastSeq = 0
    closeAttempts = 0
    events.value = []
    report.value = null
    cost.value = { tokens: 0, usd: 0 }
    clarifyQuestions.value = null
    hitlSchema.value = null

    const resp = await startWorkflow({
      workflowType: options.workflowType,
      input,
    })
    sessionId.value = resp.sessionId
    status.value = 'running'
    await openSseStream(resp.sessionId)
    return resp.sessionId
  }

  // ──────────────────── Rejoin ────────────────────
  async function rejoin(sid: string, afterSeq = 0): Promise<void> {
    sessionId.value = sid
    lastSeq = afterSeq

    // Step 1: REST authoritative — load session status + report + events in parallel
    const [statusResp, reportResp, eventsResp] = await Promise.all([
      getWorkflowStatus(sid).catch(() => null),
      getWorkflowReport(sid).catch(() => null),
      getWorkflowEvents(sid).catch(() => []),
    ])

    // Derive terminal status from REST
    if (statusResp) {
      const s = statusResp.status
      if (s === 'DONE') status.value = 'completed'
      else if (s === 'FAILED') status.value = 'error'
      else if (s === 'ABORTED') status.value = 'aborted'
    }

    // Load report (only if it has actual content)
    if (reportResp?.report && Object.keys(reportResp.report).length > 0) {
      report.value = reportResp.report
    }

    // Load historical events and derive lastSeq
    if (eventsResp && eventsResp.length > 0) {
      events.value = eventsResp
      const maxSeq = Math.max(...eventsResp.map(e => e.seq ?? 0))
      if (maxSeq > lastSeq) lastSeq = maxSeq

      // Process historical events through custom handler
      if (options.onEvent) {
        for (const evt of eventsResp) {
          options.onEvent(evt)
        }
      }
    }

    // Step 2: If session still in-progress, open SSE for incremental updates
    if (status.value === 'running' || status.value === 'idle') {
      status.value = 'running'
      await openSseStream(sid)
    }
  }

  // ──────────────────── Clarify ────────────────────
  async function submitClarify(answers: Record<string, unknown>): Promise<void> {
    if (!sessionId.value) return
    await apiSubmitClarify(sessionId.value, { answers })
    clarifyQuestions.value = null
    status.value = 'running'
    await openSseStream(sessionId.value)
  }

  // ──────────────────── HITL Confirm ────────────────────
  async function submitConfirm(action: 'approve' | 'reject', feedback?: string): Promise<void> {
    if (!sessionId.value) return
    await apiSubmitConfirm(sessionId.value, { action, feedback })
    hitlSchema.value = null
    status.value = 'running'
    await openSseStream(sessionId.value)
  }

  // ──────────────────── Rerun ────────────────────
  async function rerunFrom(nodeName: string): Promise<void> {
    if (!sessionId.value) return
    await rerunWorkflowFromNode(sessionId.value, nodeName)
    status.value = 'running'
    await openSseStream(sessionId.value)
  }

  // ──────────────────── Abort ────────────────────
  async function abort(): Promise<void> {
    if (!sessionId.value) return
    await apiAbort(sessionId.value)
    status.value = 'aborted'
    tearDown()
  }

  // ──────────────────── Disconnect ────────────────────
  function disconnect(): void {
    tearDown()
  }

  // ──────────────────── SSE Management ────────────────────
  async function openSseStream(sid: string): Promise<void> {
    tearDown()

    let url: string
    try {
      url = workflowStreamUrl(sid, lastSeq)
      url = withTicket(url, await mintSseTicket(ticketPathOf(url)))
    } catch {
      status.value = 'error'
      return
    }
    const es = new EventSource(url)
    source = es

    es.onmessage = (raw: MessageEvent) => {
      closeAttempts = 0
      const rawEvt = JSON.parse(raw.data)
      // Backend serializes Long to String, so seq may be string or number
      const seq = typeof rawEvt.seq === 'number' ? rawEvt.seq :
                  typeof rawEvt.seq === 'string' ? parseInt(rawEvt.seq, 10) : 0
      const evt: WorkflowEvent = {
        seq,
        type: rawEvt.type,
        payload: rawEvt.payload || {}
      }
      if (evt.seq <= lastSeq) return // dedup
      lastSeq = evt.seq
      events.value = [...events.value, evt]

      // Custom event handler
      if (options.onEvent) {
        options.onEvent(evt)
      }

      handleEvent(evt)
    }

    es.onerror = () => {
      if (es.readyState !== EventSource.CLOSED || source !== es) return
      // 流被彻底关了而运行还没结束：不一定是「收到了终态事件」——那条路在 handleEvent 里已经收尾并把 source 关掉，
      // 走不到这里。这里只处理「没收到终态流就断了」
      if (status.value === 'running') void reconcileAfterClose(sid)
    }
  }

  /**
   * 流断了、运行却还没结束：以 REST 为准对一次账（REST authoritative + SSE incremental）。
   *
   * 服务端的流有有效期（ram.sse.timeout-ms，默认 5 分钟），到期会主动关流，代理断连也会。票据是一次性的，
   * 浏览器自动重连带的是旧票据、必然被拒，然后彻底关闭。以前把「流被关」一律当成「已收到终态」，
   * 面板就一直停在运行中——2026-12-20 真机：架构深度分析跑了 9 分钟，后端早已完成并给出 2 个问题，页面还在转。
   * 已结束：补放断连期间的事件、取报告、收尾；还在跑：换一张新票据，从 lastSeq 之后续上。
   */
  async function reconcileAfterClose(sid: string) {
    // tearDown（断开、中止、换了运行）会让 epoch 变化：进行中的对账发现变了就停手，不能再把流续上
    const epoch = streamEpoch
    const st = await getWorkflowStatus(sid).catch(() => null)
    if (epoch !== streamEpoch) return
    if (st?.status === 'DONE') {
      await finishFromRest(sid, epoch)
      return
    }
    if (st?.status === 'FAILED') {
      status.value = 'error'
      return
    }
    if (st?.status === 'ABORTED') {
      status.value = 'aborted'
      return
    }
    closeAttempts += 1
    // 后端连不上（取不到票据）时 openSseStream 自己把状态置为 error；流一开就被关的情况退避重试，到上限为止
    if (closeAttempts > 20) {
      status.value = 'error'
      return
    }
    await new Promise<void>(resolve => {
      reopenTimer = setTimeout(resolve, Math.min(30_000, 2000 * closeAttempts))
    })
    if (epoch !== streamEpoch || status.value !== 'running' || sessionId.value !== sid) return
    await openSseStream(sid)
  }

  /** 运行已经结束但终态事件没收到：只补 lastSeq 之后的事件（不重复放），再取报告。 */
  async function finishFromRest(sid: string, epoch: number) {
    const [reportResp, eventsResp] = await Promise.all([
      getWorkflowReport(sid).catch(() => null),
      getWorkflowEvents(sid).catch(() => []),
    ])
    if (epoch !== streamEpoch) return
    for (const evt of eventsResp) {
      if (evt.seq <= lastSeq) continue
      lastSeq = evt.seq
      events.value = [...events.value, evt]
      if (options.onEvent) {
        options.onEvent(evt)
      }
      handleEvent(evt)
    }
    if (reportResp?.report && Object.keys(reportResp.report).length > 0) {
      report.value = reportResp.report
    }
    status.value = 'completed'
  }

  function handleEvent(evt: WorkflowEvent): void {
    const payload = evt.payload || {}

    switch (evt.type) {
      case 'CLARIFY_REQUIRED':
        clarifyQuestions.value = {
          nodeName: payload.nodeName as string | undefined,
          questions: Array.isArray(payload.questions) ? payload.questions as string[] : [],
        }
        status.value = 'clarify'
        tearDown()
        break

      case 'HITL_REQUIRED':
        hitlSchema.value = {
          nodeName: (payload.nodeName as string) || '',
          output: (payload.output as Record<string, unknown>) || {},
        }
        status.value = 'confirm'
        tearDown()
        break

      case 'RUN_COMPLETED':
        status.value = 'completed'
        // Try to load final report
        if (sessionId.value) {
          getWorkflowReport(sessionId.value).then(r => {
            if (r?.report) report.value = r.report
          }).catch(() => {})
        }
        tearDown()
        break

      case 'RUN_FAILED':
      case 'ERROR':
        status.value = 'error'
        tearDown()
        break

      case 'RUN_ABORTED':
        status.value = 'aborted'
        tearDown()
        break

      case 'COST': {
        const usage = payload.usage as Record<string, unknown> | undefined
        if (usage) {
          const newTokens = (usage.input_tokens as number || 0) + (usage.output_tokens as number || 0)
          if (newTokens > cost.value.tokens) {
            cost.value = { tokens: newTokens, usd: cost.value.usd }
          }
        }
        break
      }
    }
  }

  function tearDown(): void {
    streamEpoch++
    if (reopenTimer) {
      clearTimeout(reopenTimer)
      reopenTimer = null
    }
    if (source) {
      source.close()
      source = null
    }
  }

  // Auto-cleanup
  onUnmounted(() => {
    tearDown()
  })

  return {
    sessionId,
    events,
    status,
    report,
    cost,
    clarifyQuestions,
    hitlSchema,
    start,
    rejoin,
    submitClarify,
    submitConfirm,
    rerunFrom,
    abort,
    disconnect,
  }
}
