/**
 * Vue 3 composable for driving a Requirement Analysis Master (RAM) session.
 *
 * Lifecycle:
 *   idle -> running (via {@code start()})
 *         -> clarify (CLARIFY_REQUIRED arrives, EventSource closed)
 *         -> running (after {@code submitClarify()} re-opens the stream)
 *         -> completed (RUN_COMPLETED)
 *         | aborted   (RUN_ABORTED)
 *         | error     (transport / RUN_FAILED)
 *
 * The composable owns at most one {@code EventSource} at a time and tears it
 * down on terminal events, {@code disconnect()}, or replacement subscription.
 *
 * 流被关掉而运行还没结束时以 REST 为准对账（REST authoritative + SSE incremental）：
 * 已结束或停在等人的补放断连期间的事件后收尾，还在跑的换票据从 lastSeq 之后续上。
 */
import { computed, getCurrentInstance, onUnmounted, ref, type ComputedRef, type Ref } from 'vue'
import {
  abortRamSession,
  confirmRamNode,
  getRamSession,
  getRamSessionEvents,
  parseHitlGate,
  ramStreamUrl,
  resumeRamSession,
  startRamSession,
  submitRamClarify,
  type RamHitlGate,
} from '@/api/ram'
import { mintSseTicket, ticketPathOf, withTicket } from '@/api/sse-ticket'
import type { SessionInfoResponse } from '@/api/ram'
import type { ClarifySchema, HitlSchema, RamCostSnapshot, RamEvent, RamStatus } from '@/types/ram'

export interface UseRamSessionReturn {
  sessionId: Ref<string | null>
  events: Ref<RamEvent[]>
  status: Ref<RamStatus>
  cost: ComputedRef<RamCostSnapshot>
  clarifyQuestions: Ref<ClarifySchema | null>
  hitlSchema: Ref<HitlSchema | null>
  /**
   * 挂着的人工门的摘要（2026-12-15）：普通节点确认只有 nodeName；
   * kind === 'verify_rework' 的是末尾校验没过的校验门，带 blockers / attempt，页面要单独做一张卡。
   */
  hitlGate: Ref<RamHitlGate | null>
  start: (rawInput: string, projectPath: string) => Promise<string>
  submitClarify: (answers: Record<string, unknown>) => Promise<void>
  submitConfirm: (
    action: 'approve' | 'reject' | 'edit',
    feedback?: string,
    editedOutput?: Record<string, unknown>
  ) => Promise<void>
  resume: () => Promise<void>
  abort: () => Promise<void>
  rejoin: (sid: string, afterSeq?: number) => Promise<void>
  disconnect: () => void
}

function asNumber(value: unknown): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : 0
}

/** 会话不再往前跑的状态：已结束，或停在等人（澄清 / 人工门）。流断了之后按它决定是收尾还是续上。 */
const SETTLED_STATUSES = new Set(['DONE', 'FAILED', 'ABORTED', 'WAITING_CLARIFY', 'WAITING_HITL'])

// Diagnostic logger for the RAM session lifecycle. Uses console.info so
// messages are visible in the default browser console filter level.
const dbg = (...args: unknown[]): void => {
  // eslint-disable-next-line no-console
  console.info('[RAM]', ...args)
}

export function useRamSession(): UseRamSessionReturn {
  const sessionId: Ref<string | null> = ref(null)
  const events: Ref<RamEvent[]> = ref([])
  const status: Ref<RamStatus> = ref('idle')
  const clarifyQuestions: Ref<ClarifySchema | null> = ref(null)
  const hitlSchema: Ref<HitlSchema | null> = ref(null)
  const hitlGate: Ref<RamHitlGate | null> = ref(null)
  const tokens = ref(0)
  const usd = ref(0)
  // Highest seq we have already processed. Survives stream re-opens (clarify /
  // resume) so we never double-count events that the backend re-emits.
  const lastSeq = ref(0)

  let source: EventSource | null = null
  /** 流被服务端关掉后重新对账的退避：连续被关的次数越多等得越久（每收到一条事件清零） */
  let closeAttempts = 0
  let reopenTimer: ReturnType<typeof setTimeout> | null = null
  /** 每次 tearDown 加一：进行中的对账据此知道流已经被主动断开或换成了别的运行 */
  let streamEpoch = 0

  const cost: ComputedRef<RamCostSnapshot> = computed(() => ({
    tokens: tokens.value,
    usd: usd.value
  }))

  const tearDown = (): void => {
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

  const handleEvent = (raw: MessageEvent): void => {
    let parsed: RamEvent | null = null
    try {
      const data = JSON.parse(raw.data as string) as Partial<RamEvent>
      // Backend serializes Long to String (JacksonConfig), so seq may be string or number
      const seqVal = typeof data.seq === 'number' ? data.seq :
                     typeof data.seq === 'string' ? parseInt(data.seq, 10) : NaN
      if (data && typeof data.type === 'string' && !isNaN(seqVal) && seqVal >= 0) {
        parsed = {
          seq: seqVal,
          type: data.type,
          payload: (data.payload ?? {}) as Record<string, unknown>
        }
      }
    } catch (err) {
      dbg('handleEvent JSON.parse failed', err, raw.data)
      // ignore malformed event
    }
    if (!parsed) {
      dbg('handleEvent dropped event (unparsed or missing seq/type)')
      return
    }
    applyEvent(parsed)
  }

  /** 处理一条事件：流上来的和断了之后从 REST 补放的走同一条路（去重、用量、状态流转）。 */
  const applyEvent = (parsed: RamEvent): void => {
    dbg('event', { seq: parsed.seq, type: parsed.type, payload: parsed.payload })
    // Dedup: skip seqs we've already processed (re-opens after clarify/resume
    // will start the SSE poll at lastSeq via ?afterSeq=, but defend in depth).
    if (parsed.seq <= lastSeq.value) {
      dbg('event dedup-skip', { seq: parsed.seq, lastSeq: lastSeq.value })
      return
    }
    lastSeq.value = parsed.seq
    events.value = [...events.value, parsed]

    const usage = parsed.payload['usage']
    if (usage && typeof usage === 'object') {
      const u = usage as Record<string, unknown>
      // When the backend reports a cumulative snapshot, replace the accumulator
      // instead of adding; otherwise treat the values as deltas.
      const cumulative = u['cumulative'] === true
      const tokensVal = asNumber(u['tokens'])
      const usdVal = asNumber(u['cost_usd'])
      if (cumulative) {
        tokens.value = tokensVal
        usd.value = usdVal
      } else {
        tokens.value += tokensVal
        usd.value += usdVal
      }
    }

    switch (parsed.type) {
      case 'CLARIFY_REQUIRED':
      case 'CLARIFY_REQ': {
        const payload = parsed.payload
        const questions = Array.isArray(payload['questions'])
          ? (payload['questions'] as unknown[]).map((q) => String(q))
          : []
        clarifyQuestions.value = {
          nodeName: typeof payload['nodeName'] === 'string' ? (payload['nodeName'] as string) : undefined,
          questions
        }
        status.value = 'clarify'
        dbg('status -> clarify', clarifyQuestions.value)
        tearDown()
        break
      }
      case 'HITL_REQUIRED':
      case 'HITL_REQ': {
        const payload = parsed.payload
        hitlSchema.value = {
          nodeName: typeof payload['nodeName'] === 'string' ? (payload['nodeName'] as string) : '',
          output: (payload['output'] ?? {}) as Record<string, unknown>
        }
        // 校验门（kind = verify_rework）比普通节点确认多带阻塞项和第几次校验
        hitlGate.value = parseHitlGate(payload)
        status.value = 'confirm'
        dbg('status -> confirm', hitlSchema.value)
        tearDown()
        break
      }
      case 'RUN_COMPLETED':
        status.value = 'completed'
        dbg('status -> completed')
        tearDown()
        break
      case 'RUN_ABORTED':
        status.value = 'aborted'
        dbg('status -> aborted')
        tearDown()
        break
      case 'RUN_FAILED':
      case 'ERROR':
        status.value = 'error'
        dbg('status -> error type=' + parsed.type + ' payload=', parsed.payload)
        tearDown()
        break
      default:
        if (status.value === 'idle') {
          status.value = 'running'
          dbg('status -> running (first non-terminal event)')
        }
    }
  }

  const openStream = async (sid: string): Promise<void> => {
    tearDown()
    let url: string
    try {
      url = ramStreamUrl(sid, lastSeq.value)
      url = withTicket(url, await mintSseTicket(ticketPathOf(url)))
    } catch {
      status.value = 'error'
      return
    }
    dbg('openStream', { sid, afterSeq: lastSeq.value, url })
    const es = new EventSource(url)
    let consecutiveErrors = 0
    es.onopen = () => {
      consecutiveErrors = 0
      dbg('SSE onopen', { sid, readyState: es.readyState, url })
    }
    es.onmessage = (raw) => {
      consecutiveErrors = 0
      closeAttempts = 0
      handleEvent(raw)
    }
    es.onerror = (evt) => {
      consecutiveErrors++
      dbg('SSE onerror', { sid, readyState: es.readyState, status: status.value, consecutiveErrors, eventType: evt.type, url })
      // 已被换掉或主动关掉的流再来 error，不算数
      if (source !== es) return
      if (es.readyState === EventSource.CLOSED) {
        // 流被彻底关了而运行还没结束：不一定是「收到了终态事件」——那条路在 applyEvent 里已经收尾并把 source 关掉，
        // 走不到这里。这里只处理「没收到终态流就断了」
        if (status.value === 'running') void reconcileAfterClose(sid)
      } else if (consecutiveErrors > 10 && status.value === 'running') {
        // 浏览器一直在自动重连（带的是旧票据，必然被拒）：不再干等它自己放弃，关掉这条流直接对账
        dbg('SSE too many consecutive errors, reconciling')
        tearDown()
        void reconcileAfterClose(sid)
      }
    }
    source = es
    dbg('EventSource created', { sid, url, readyState: es.readyState })
  }

  /**
   * 流断了、运行却还没结束：以 REST 为准对一次账（REST authoritative + SSE incremental），和架构分析（useWorkflow）同一条路。
   *
   * 服务端的流有有效期（30 分钟），到期会主动关流，代理断连也会。票据是一次性的，浏览器自动重连带的是旧票据、
   * 必然被拒，然后彻底关闭。以前把「流被关」一律当成「出错」：后端还在跑，页面却报了失败；
   * 后端早已跑完（或停在人工门）的，结论和要确认的东西也出不来。
   * 已结束或停在等人：补放断连期间的事件、按会话信息收尾；还在跑：换一张新票据，从 lastSeq 之后续上。
   */
  const reconcileAfterClose = async (sid: string): Promise<void> => {
    // tearDown（断开、中止、换了运行）会让 epoch 变化：进行中的对账发现变了就停手，不能再把流续上
    const epoch = streamEpoch
    const info = await getRamSession(sid).catch(() => null)
    if (epoch !== streamEpoch) return
    if (info && (SETTLED_STATUSES.has(info.status) || info.clarifyPending || info.hitlPending)) {
      await finishFromRest(sid, info, epoch)
      return
    }
    closeAttempts += 1
    // 后端连不上（取不到票据）时 openStream 自己把状态置为 error；流一开就被关的情况退避重试，到上限为止
    if (closeAttempts > 20) {
      dbg('reconcile: given up after too many closes')
      status.value = 'error'
      tearDown()
      return
    }
    await new Promise<void>((resolve) => {
      reopenTimer = setTimeout(resolve, Math.min(30_000, 2000 * closeAttempts))
    })
    if (epoch !== streamEpoch || status.value !== 'running' || sessionId.value !== sid) return
    await openStream(sid)
  }

  /** 运行已经结束（或停在等人）而那些事件没收到：只补 lastSeq 之后的事件（不重复放），再按会话信息把状态落定。 */
  const finishFromRest = async (sid: string, info: SessionInfoResponse, epoch: number): Promise<void> => {
    const missed = await getRamSessionEvents(sid).catch(() => [])
    if (epoch !== streamEpoch) return
    for (const e of missed) {
      if (!e || typeof e.type !== 'string') continue
      applyEvent({ seq: e.seq, type: e.type, payload: (e.payload ?? {}) as Record<string, unknown> })
    }
    // 老会话的事件流不一定有收尾那一条（2026-12-16 角色复测：DB 已 DONE 但缺 RUN_COMPLETED）：补放完还在跑，就按会话信息落定
    if (status.value === 'running') applySessionInfo(info)
  }

  /** 按会话信息把状态落定（事件流里缺收尾事件时的兜底）：终态直接落，澄清 / 人工门带上会话信息里的摘要。 */
  const applySessionInfo = (info: SessionInfoResponse): void => {
    const s = info.status
    if (s === 'DONE') {
      status.value = 'completed'
    } else if (s === 'FAILED') {
      status.value = 'error'
    } else if (s === 'ABORTED') {
      status.value = 'aborted'
    } else if (s === 'WAITING_CLARIFY' || info.clarifyPending) {
      if (!clarifyQuestions.value) {
        clarifyQuestions.value = { nodeName: info.currentNode ?? undefined, questions: [] }
      }
      status.value = 'clarify'
    } else if (s === 'WAITING_HITL' || info.hitlPending) {
      if (!hitlSchema.value) {
        hitlSchema.value = { nodeName: info.hitlNodeName ?? '', output: {} }
      }
      hitlGate.value = info.hitlGate ?? null
      status.value = 'confirm'
    }
    tearDown()
  }

  const start = async (rawInput: string, projectPath: string | undefined, projectPaths?: string[]): Promise<string> => {
    dbg('start() called', { rawInput, projectPath, projectPaths })
    // 全新的运行：旧流和挂在它上面的对账一并作废
    tearDown()
    closeAttempts = 0
    events.value = []
    clarifyQuestions.value = null
    hitlSchema.value = null
    hitlGate.value = null
    tokens.value = 0
    usd.value = 0
    lastSeq.value = 0
    status.value = 'running'
    try {
      const resp = await startRamSession({ rawInput, projectPath, projectPaths })
      dbg('start() POST /sessions OK', resp)
      sessionId.value = resp.sessionId
      await openStream(resp.sessionId)
      return resp.sessionId
    } catch (err: unknown) {
      dbg('start() POST /sessions FAILED', err)
      status.value = 'error'
      throw err
    }
  }

  const submitClarify = async (answers: Record<string, unknown>): Promise<void> => {
    if (!sessionId.value) {
      throw new Error('no active session')
    }
    const resp = await submitRamClarify(sessionId.value, answers)
    clarifyQuestions.value = null

    // The backend dispatches the orchestrator asynchronously and returns
    // immediately.  We always open an SSE stream to track subsequent events
    // (CHECKPOINT, HITL_REQ, RUN_COMPLETED, etc.).
    status.value = 'running'
    if (typeof resp.nextSeq === 'number' && resp.nextSeq > lastSeq.value) {
      lastSeq.value = resp.nextSeq
    }
    await openStream(sessionId.value)
  }

  const submitConfirm = async (
    action: 'approve' | 'reject' | 'edit',
    feedback?: string,
    editedOutput?: Record<string, unknown>
  ): Promise<void> => {
    if (!sessionId.value || !hitlSchema.value) {
      throw new Error('no active HITL request')
    }
    await confirmRamNode(sessionId.value, {
      nodeName: hitlSchema.value.nodeName,
      action,
      feedback,
      editedOutput
    })
    hitlSchema.value = null
    hitlGate.value = null
    status.value = 'running'
    await openStream(sessionId.value)
  }

  const resume = async (): Promise<void> => {
    if (!sessionId.value) {
      throw new Error('no active session')
    }
    await resumeRamSession(sessionId.value)
    status.value = 'running'
    await openStream(sessionId.value)
  }

  const abort = async (): Promise<void> => {
    if (!sessionId.value) {
      throw new Error('no active session')
    }
    await abortRamSession(sessionId.value)
    status.value = 'aborted'
    tearDown()
  }

  const disconnect = (): void => {
    tearDown()
  }

  /**
   * Re-attach to an in-flight session (e.g. after a page refresh or switching
   * from the session list). Resets all composable state before loading the new
   * session so no data leaks from a prior session.
   */
  const rejoin = async (sid: string, afterSeq = 0): Promise<void> => {
    // Reset all state to avoid leaking data from a prior session
    tearDown()
    closeAttempts = 0
    events.value = []
    clarifyQuestions.value = null
    hitlSchema.value = null
    hitlGate.value = null
    tokens.value = 0
    usd.value = 0
    lastSeq.value = 0
    sessionId.value = sid

    // Load historical events from REST so page refresh doesn't lose content
    try {
      const [allEvents, sessionInfo] = await Promise.all([
        getRamSessionEvents(sid),
        getRamSession(sid).catch(() => null)
      ])

      // Derive status from session info (authoritative source)
      if (sessionInfo) {
        const s = sessionInfo.status
        if (s === 'DONE') {
          status.value = 'completed'
        } else if (s === 'FAILED') {
          status.value = 'error'
        } else if (s === 'ABORTED') {
          status.value = 'aborted'
        }
        // 还挂着的人工门：以会话信息为准（带 kind / blockers / attempt，校验门靠它认出来）
        if (sessionInfo.hitlPending && sessionInfo.hitlGate) {
          hitlGate.value = sessionInfo.hitlGate
        }
      }

      if (allEvents && allEvents.length > 0) {
        // Coerce API shape (type: string | null) to canonical type (type: string).
        const normalized: RamEvent[] = allEvents.map((e) => ({
          seq: e.seq,
          type: e.type ?? '',
          payload: e.payload as Record<string, unknown>
        }))
        events.value = normalized
        const maxSeq = normalized.reduce((max, e) => Math.max(max, e.seq ?? 0), 0)
        if (maxSeq > lastSeq.value) lastSeq.value = maxSeq
        dbg('rejoin: loaded', allEvents.length, 'historical events, maxSeq=', maxSeq)

        // Derive clarify/hitl status from historical events
        // Process in reverse to find the latest state
        // 只认还没回答的请求：倒着扫先碰到回答（CLARIFY_RES / HITL_RES），它前面那条请求就是处理过的，不再挂着。
        // RAM 的收尾事件不落库（流上临场补发），校验门「确认接受」之后点「生成技术方案」会重进会话，
        // 不这样的话会扫回那条已经答过的 HITL_REQ，「校验未通过，需要返工」在技术方案生成时再弹一次（2026-12-21 真实栈）
        let clarifyAnswered = false
        let hitlAnswered = false
        for (let i = allEvents.length - 1; i >= 0; i--) {
          const ev = allEvents[i]
          if (!ev || typeof ev.type !== 'string') continue
          const payload = (ev.payload ?? {}) as Record<string, unknown>

          if (ev.type === 'CLARIFY_RES') clarifyAnswered = true
          if (ev.type === 'HITL_RES') hitlAnswered = true

          if ((ev.type === 'CLARIFY_REQUIRED' || ev.type === 'CLARIFY_REQ') && !clarifyQuestions.value && !clarifyAnswered) {
            const questions = Array.isArray(payload['questions'])
              ? (payload['questions'] as unknown[]).map((q) => String(q))
              : []
            clarifyQuestions.value = {
              nodeName: typeof payload['nodeName'] === 'string' ? (payload['nodeName'] as string) : undefined,
              questions
            }
          }
          if ((ev.type === 'HITL_REQUIRED' || ev.type === 'HITL_REQ') && !hitlSchema.value && !hitlAnswered) {
            hitlSchema.value = {
              nodeName: typeof payload['nodeName'] === 'string' ? (payload['nodeName'] as string) : '',
              output: (payload['output'] ?? {}) as Record<string, unknown>
            }
            if (!hitlGate.value) hitlGate.value = parseHitlGate(payload)
          }
          // Terminal events take precedence — break early
          if (ev.type === 'RUN_COMPLETED') { break }
          if (ev.type === 'RUN_FAILED' || ev.type === 'ERROR') { break }
          if (ev.type === 'RUN_ABORTED') { break }
        }

        // Derive status from events only if session info didn't provide a terminal status
        if (status.value === 'idle' || status.value === 'running') {
          const lastEvent = allEvents[allEvents.length - 1]
          if (lastEvent) {
            const t = lastEvent.type
            if (t === 'RUN_COMPLETED') {
              status.value = 'completed'
            } else if (t === 'RUN_FAILED' || t === 'ERROR') {
              status.value = 'error'
            } else if (t === 'RUN_ABORTED') {
              status.value = 'aborted'
            } else if (t === 'CLARIFY_REQUIRED' || t === 'CLARIFY_REQ') {
              status.value = 'clarify'
            } else if (t === 'HITL_REQUIRED' || t === 'HITL_REQ') {
              status.value = 'confirm'
            } else {
              status.value = 'running'
            }
          }
        }
      }
    } catch (e) {
      dbg('rejoin: failed to load historical events', e)
    }

    if (afterSeq > lastSeq.value) {
      lastSeq.value = afterSeq
    }
    // Only open SSE if the session is still in-progress
    if (status.value === 'running' || status.value === 'idle') {
      status.value = 'running'
      openStream(sid)
    }
  }

  // Best-effort auto-cleanup when used inside a component instance. Callers
  // outside a setup() context (e.g. tests) just don't get this hook.
  if (getCurrentInstance()) {
    onUnmounted(() => {
      tearDown()
    })
  }

  return {
    sessionId,
    events,
    status,
    cost,
    clarifyQuestions,
    hitlSchema,
    hitlGate,
    start,
    submitClarify,
    submitConfirm,
    resume,
    abort,
    rejoin,
    disconnect
  }
}
