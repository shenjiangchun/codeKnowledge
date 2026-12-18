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

export function useMergeAnalysisSession(): UseMergeAnalysisReturn {
  const sessionId = ref('')
  const status = ref<MergeAnalysisStatus>('idle')
  const events = ref<MergeAnalysisEvent[]>([])
  const currentNode = ref('')
  const lastSeq = ref(0)
  const queuePosition = ref(0)

  let source: EventSource | null = null
  let queuePollTimer: ReturnType<typeof setInterval> | null = null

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
    if (!parsed || parsed.seq <= lastSeq.value) return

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
    es.onmessage = handleEvent
    es.onerror = () => {
      if (es.readyState === EventSource.CLOSED && status.value === 'running') {
        status.value = 'error'
        tearDown()
      }
    }
    source = es
  }

  const start = async (
    projectPath: string,
    sourceBranch: string,
    targetBranch: string
  ): Promise<string> => {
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
