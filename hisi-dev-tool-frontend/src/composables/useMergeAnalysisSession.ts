import { getCurrentInstance, onUnmounted, ref, type Ref } from 'vue'
import { startMergeAnalysis, mergeAnalysisStreamUrl, getMergeAnalysisSessionEvents, getMergeAnalysisSession } from '@/api/merge-analysis'
import { mintSseTicket, ticketPathOf, withTicket } from '@/api/sse-ticket'
import type { MergeAnalysisEvent, MergeAnalysisStatus } from '@/types/merge-analysis'

export interface UseMergeAnalysisReturn {
  sessionId: Ref<string>
  status: Ref<MergeAnalysisStatus>
  events: Ref<MergeAnalysisEvent[]>
  currentNode: Ref<string>
  lastSeq: Ref<number>
  /** 单飞队列排队位置（1 = 即将执行；v6.0 T1.5） */
  queuePosition: Ref<number>
  start: (projectPath: string, sourceBranch: string, targetBranch: string) => Promise<string>
  rejoin: (sid: string, afterSeq?: number) => Promise<void>
  disconnect: () => void
}

/** 排队位次刷新间隔：等待队列每前进一位，页面跟着变 */
const QUEUE_POLL_MS = 3000

type MergeSessionInfo = Awaited<ReturnType<typeof getMergeAnalysisSession>>

/** 会话不再往前跑的状态：已结束，或停在结论确认门。流断了之后按它决定是收尾还是续上。 */
const SETTLED_STATUSES = new Set(['DONE', 'FAILED', 'ABORTED', 'WAITING_CONFIRM'])

export function useMergeAnalysisSession(): UseMergeAnalysisReturn {
  const sessionId = ref('')
  const status = ref<MergeAnalysisStatus>('idle')
  const events = ref<MergeAnalysisEvent[]>([])
  const currentNode = ref('')
  const lastSeq = ref(0)
  const queuePosition = ref(0)

  let source: EventSource | null = null
  let queuePollTimer: ReturnType<typeof setInterval> | null = null
  /** 流被服务端关掉后重新对账的退避：连续被关的次数越多等得越久（每收到一条事件清零） */
  let closeAttempts = 0
  let reopenTimer: ReturnType<typeof setTimeout> | null = null
  /** 每次 tearDown 加一：进行中的对账据此知道流已经被主动断开或换成了别的运行 */
  let streamEpoch = 0

  const stopQueuePolling = (): void => {
    if (queuePollTimer !== null) {
      clearInterval(queuePollTimer)
      queuePollTimer = null
    }
  }

  /** 排队中（位置 > 1）时轮询会话信息刷新位次；轮到自己执行（位置 ≤ 1）即停。 */
  const pollQueuePosition = (sid: string): void => {
    stopQueuePolling()
    queuePollTimer = setInterval(async () => {
      try {
        const session = await getMergeAnalysisSession(sid)
        queuePosition.value = session.queuePosition ?? 0
        if (queuePosition.value <= 1) stopQueuePolling()
      } catch {
        // 取不到就保持上次位次，下个周期再试
      }
    }, QUEUE_POLL_MS)
  }

  const tearDown = (): void => {
    streamEpoch++
    if (reopenTimer) {
      clearTimeout(reopenTimer)
      reopenTimer = null
    }
    stopQueuePolling()
    if (source) {
      source.close()
      source = null
    }
  }

  const handleEvent = (raw: MessageEvent): void => {
    let parsed: MergeAnalysisEvent | null = null
    try {
      const data = JSON.parse(raw.data as string) as Partial<MergeAnalysisEvent>
      if (data && typeof data.seq === 'number') {
        parsed = {
          seq: data.seq,
          type: typeof data.type === 'string' ? data.type : '',
          payload: (data.payload ?? {}) as Record<string, unknown>
        }
      }
    } catch {
      return
    }
    if (parsed) applyEvent(parsed)
  }

  /** 处理一条事件：流上来的和断了之后从 REST 补放的走同一条路（去重、节点、状态流转）。 */
  const applyEvent = (parsed: MergeAnalysisEvent): void => {
    if (parsed.seq <= lastSeq.value) return

    // 自己的事件到了 = 已轮到执行，排队提示让位给执行进度
    queuePosition.value = 0
    stopQueuePolling()

    lastSeq.value = parsed.seq
    events.value = [...events.value, parsed]

    if (parsed.type === 'CHECKPOINT') {
      const node = parsed.payload['nodeName'] ?? parsed.payload['node']
      if (typeof node === 'string') {
        currentNode.value = node
      }
    }

    switch (parsed.type) {
      case 'RUN_COMPLETED':
        status.value = 'completed'
        tearDown()
        break
      case 'RUN_FAILED':
      case 'ERROR':
        status.value = 'error'
        tearDown()
        break
      case 'HITL_REQUIRED':
        // 结论已产出、等人确认：切到确认面板并关流
        status.value = 'waiting_confirm'
        tearDown()
        break
      default:
        if (status.value === 'idle') {
          status.value = 'running'
        }
    }
  }

  const openStream = async (sid: string): Promise<void> => {
    tearDown()
    let url: string
    try {
      url = mergeAnalysisStreamUrl(sid, lastSeq.value)
      url = withTicket(url, await mintSseTicket(ticketPathOf(url)))
    } catch {
      status.value = 'error'
      return
    }
    const es = new EventSource(url)
    es.onmessage = (raw) => {
      closeAttempts = 0
      handleEvent(raw)
    }
    es.onerror = () => {
      // 已被换掉或主动关掉的流再来 error，不算数
      if (source !== es) return
      // 流被彻底关了而运行还没结束：不一定是「收到了终态事件」——那条路在 applyEvent 里已经收尾并把 source 关掉，
      // 走不到这里。这里只处理「没收到终态流就断了」
      if (es.readyState === EventSource.CLOSED && status.value === 'running') {
        void reconcileAfterClose(sid)
      }
    }
    source = es
  }

  /**
   * 流断了、运行却还没结束：以 REST 为准对一次账（REST authoritative + SSE incremental），和架构分析（useWorkflow）同一条路。
   *
   * 服务端的流有有效期（30 分钟），到期会主动关流，代理断连也会。票据是一次性的，浏览器自动重连带的是旧票据、
   * 必然被拒，然后彻底关闭。以前把「流被关」一律当成「出错」：后端还在跑，页面却报了失败；
   * 后端早已跑完（或停在结论确认门）的，结论和要确认的东西也出不来。
   * 已结束或停在确认门：补放断连期间的事件、按会话信息收尾；还在跑：换一张新票据，从 lastSeq 之后续上。
   */
  const reconcileAfterClose = async (sid: string): Promise<void> => {
    // tearDown（断开、换了运行）会让 epoch 变化：进行中的对账发现变了就停手，不能再把流续上
    const epoch = streamEpoch
    const session = await getMergeAnalysisSession(sid).catch(() => null)
    if (epoch !== streamEpoch) return
    if (session && SETTLED_STATUSES.has(session.status)) {
      await finishFromRest(sid, session, epoch)
      return
    }
    closeAttempts += 1
    // 后端连不上（取不到票据）时 openStream 自己把状态置为 error；流一开就被关的情况退避重试，到上限为止
    if (closeAttempts > 20) {
      status.value = 'error'
      tearDown()
      return
    }
    await new Promise<void>((resolve) => {
      reopenTimer = setTimeout(resolve, Math.min(30_000, 2000 * closeAttempts))
    })
    if (epoch !== streamEpoch || status.value !== 'running' || sessionId.value !== sid) return
    await openStream(sid)
    // 位次以会话信息为准；还在排队的会话（刷新页面/驳回重跑后）接着轮询
    if (session) queuePosition.value = session.queuePosition ?? 0
    if (queuePosition.value > 1) pollQueuePosition(sid)
  }

  /** 运行已经结束（或停在确认门）而那些事件没收到：只补 lastSeq 之后的事件（不重复放），再按会话信息把状态落定。 */
  const finishFromRest = async (sid: string, session: MergeSessionInfo, epoch: number): Promise<void> => {
    const missed = await getMergeAnalysisSessionEvents(sid).catch(() => [])
    if (epoch !== streamEpoch) return
    for (const e of missed) {
      if (!e || typeof e.type !== 'string') continue
      applyEvent({ seq: e.seq, type: e.type, payload: e.payload ?? {} })
    }
    // 事件流里不一定有收尾那一条（2026-12-16 角色复测：DB 已 DONE 但事件流缺 RUN_COMPLETED）：补放完还在跑，就按会话信息落定
    if (status.value === 'running') {
      queuePosition.value = 0
      if (session.status === 'WAITING_CONFIRM') status.value = 'waiting_confirm'
      else if (session.status === 'DONE') status.value = 'completed'
      else status.value = 'error'
    }
    tearDown()
  }

  const start = async (
    projectPath: string,
    sourceBranch: string,
    targetBranch: string
  ): Promise<string> => {
    // 全新的运行：旧流和挂在它上面的对账一并作废
    tearDown()
    closeAttempts = 0
    events.value = []
    currentNode.value = ''
    lastSeq.value = 0
    status.value = 'running'
    try {
      const resp = await startMergeAnalysis({ projectPath, sourceBranch, targetBranch })
      sessionId.value = resp.sessionHandle
      queuePosition.value = resp.queuePosition ?? 0
      await openStream(resp.sessionHandle)
      // openStream 会先 tearDown，轮询必须排在它后面起
      if (queuePosition.value > 1) pollQueuePosition(resp.sessionHandle)
      return resp.sessionHandle
    } catch {
      status.value = 'error'
      throw new Error('Failed to start merge analysis session')
    }
  }

  const rejoin = async (sid: string, afterSeq = 0): Promise<void> => {
    // Reset all state to avoid leaking data from a prior session
    tearDown()
    closeAttempts = 0
    events.value = []
    currentNode.value = ''
    lastSeq.value = 0
    sessionId.value = sid

    // Load historical events from REST before opening SSE
    try {
      const allEvents = await getMergeAnalysisSessionEvents(sid)
      if (allEvents && allEvents.length > 0) {
        events.value = allEvents.map(e => ({
          seq: e.seq,
          type: e.type ?? '',
          payload: e.payload ?? {}
        }))
        const maxSeq = allEvents.reduce((max, e) => Math.max(max, e.seq ?? 0), 0)
        if (maxSeq > lastSeq.value) lastSeq.value = maxSeq
      }
    } catch { /* ignore — SSE will still work */ }

    // 会话状态以 REST 为准（终态/待确认不建流）
    try {
      const session = await getMergeAnalysisSession(sid)
      queuePosition.value = session.queuePosition ?? 0
      if (session.status === 'WAITING_CONFIRM') status.value = 'waiting_confirm'
      else if (session.status === 'DONE') status.value = 'completed'
      else if (session.status === 'FAILED' || session.status === 'ABORTED') status.value = 'error'
      else status.value = 'running'
    } catch {
      // 拿不到状态就按事件兜底。决策人已答复（HITL_RES 在 HITL_REQ 之后）而没见到完成事件：
      // 老会话的完成事件可能没写全（2026-12-16 角色复测：DB 已 DONE 但事件流缺 RUN_COMPLETED），按完成对待，
      // 别把「导出 MD」永久禁掉。
      const types = events.value.map(e => e.type)
      const hitlRes = types.lastIndexOf('HITL_RES')
      const hitlReq = types.lastIndexOf('HITL_REQ')
      if (hitlReq >= 0 && hitlRes > hitlReq) {
        status.value = 'completed'
      } else if (types.includes('HITL_REQ') && !types.includes('RUN_COMPLETED')) {
        status.value = 'waiting_confirm'
      } else if (status.value === 'idle') {
        status.value = 'running'
      }
    }

    if (afterSeq > lastSeq.value) {
      lastSeq.value = afterSeq
    }
    // Only open SSE if session is still in-progress
    if (status.value === 'running') {
      await openStream(sid)
      // 回到还在排队的会话（刷新页面/驳回重跑后）：接着轮询位次
      if (queuePosition.value > 1) pollQueuePosition(sid)
    }
  }

  const disconnect = (): void => {
    tearDown()
  }

  if (getCurrentInstance()) {
    onUnmounted(() => tearDown())
  }

  return { sessionId, status, events, currentNode, lastSeq, queuePosition, start, rejoin, disconnect }
}
