/**
 * useMergeAnalysisSession 的事件流被服务端关掉之后：以 REST 为准对账（REST authoritative + SSE incremental），
 * 和架构分析（useWorkflow.spec.ts）同一条路。
 *
 * 2026-12-20 真机（最终轮体验验证 docs/23 §8.4）：合入分析的事件流断了以后页面直接报失败，后端却还在跑。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    startMergeAnalysis: vi.fn(),
    getMergeAnalysisSession: vi.fn(),
    getMergeAnalysisSessionEvents: vi.fn(),
    mintSseTicket: vi.fn(),
  },
}))
// @/utils/request 会拉起路由等一串模块，这里用不上
vi.mock('@/utils/request', () => ({ default: { get: vi.fn(), post: vi.fn() } }))
vi.mock('@/api/merge-analysis', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/merge-analysis')>()),
  startMergeAnalysis: mocks.startMergeAnalysis,
  getMergeAnalysisSession: mocks.getMergeAnalysisSession,
  getMergeAnalysisSessionEvents: mocks.getMergeAnalysisSessionEvents,
}))
vi.mock('@/api/sse-ticket', () => ({
  mintSseTicket: mocks.mintSseTicket,
  ticketPathOf: (url: string) => url.replace(/^https?:\/\/[^/]+/i, '').split(/[?#]/)[0],
  withTicket: (url: string, ticket: string) => `${url}${url.includes('?') ? '&' : '?'}ticket=${ticket}`,
}))

/** EventSource 的替身：能像服务端流到期那样先「自动重连中」再「彻底关闭」。 */
class FakeEventSource {
  static instances: FakeEventSource[] = []
  /** 置为 true：新开的流在下一拍就被关（模拟一开就被拒） */
  static closeImmediately = false
  static readonly CONNECTING = 0
  static readonly OPEN = 1
  static readonly CLOSED = 2
  readyState = FakeEventSource.CONNECTING
  onmessage: ((e: { data: string }) => void) | null = null
  onerror: (() => void) | null = null
  url: string
  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
    if (FakeEventSource.closeImmediately) {
      queueMicrotask(() => this.serverClosed())
    }
  }
  close() { this.readyState = FakeEventSource.CLOSED }
  /** 服务端流到期：浏览器先自动重连（CONNECTING + error），带旧票据被拒后彻底关闭（CLOSED + error） */
  serverClosed() {
    this.onerror?.()
    this.readyState = FakeEventSource.CLOSED
    this.onerror?.()
  }
  emit(evt: { seq: number; type: string; payload?: Record<string, unknown> }) {
    this.readyState = FakeEventSource.OPEN
    this.onmessage?.({ data: JSON.stringify(evt) })
  }
}

type Session = ReturnType<typeof import('../useMergeAnalysisSession').useMergeAnalysisSession>
let session: Session | undefined
async function setup(): Promise<Session> {
  const { useMergeAnalysisSession } = await import('../useMergeAnalysisSession')
  session = useMergeAnalysisSession()
  await session.start('C:\\proj', 'main', 'dev')
  return session
}

const running = { status: 'RUNNING', currentNode: '', lastSeq: 0, queuePosition: 1 }

describe('useMergeAnalysisSession：事件流被服务端关掉之后', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeEventSource.instances = []
    FakeEventSource.closeImmediately = false
    vi.stubGlobal('EventSource', FakeEventSource)
    mocks.startMergeAnalysis.mockReset().mockResolvedValue({ sessionHandle: 'm1', queuePosition: 1 })
    mocks.mintSseTicket.mockReset().mockImplementation(async () => `t${FakeEventSource.instances.length + 1}-fresh`)
    mocks.getMergeAnalysisSession.mockReset().mockResolvedValue({ ...running })
    mocks.getMergeAnalysisSessionEvents.mockReset().mockResolvedValue([])
  })
  afterEach(() => {
    session?.disconnect()
    session = undefined
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('运行还在跑：换一张新票据，从已收到的事件之后续上（不再直接报失败）', async () => {
    const ma = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'diff_extract' } })

    first.serverClosed()
    await flushPromises()
    expect(ma.status.value).toBe('running')
    expect(FakeEventSource.instances).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(FakeEventSource.instances).toHaveLength(2)
    expect(FakeEventSource.instances[1].url).toContain('/merge-analysis/sessions/m1/stream?afterSeq=1')
    expect(FakeEventSource.instances[1].url).toContain('ticket=t2-fresh')
    FakeEventSource.instances[1].emit({ seq: 2, type: 'CHECKPOINT', payload: { nodeName: 'impact_analysis' } })
    expect(ma.events.value.map(e => e.seq)).toEqual([1, 2])
    expect(ma.currentNode.value).toBe('impact_analysis')
  })

  it('还在排队：续上之后位次以会话信息为准，接着轮询', async () => {
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, queuePosition: 2 })
    const ma = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(FakeEventSource.instances).toHaveLength(2)
    expect(ma.queuePosition.value).toBe(2)
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, queuePosition: 1 })
    await vi.advanceTimersByTimeAsync(3000)
    expect(ma.queuePosition.value).toBe(1)
  })

  it('运行其实已经结束：补放断连期间的事件、收尾，不再重连', async () => {
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'DONE', lastSeq: 3 })
    mocks.getMergeAnalysisSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'diff_extract' } },
      { seq: 2, type: 'CHECKPOINT', payload: { nodeName: 'test_scope' } },
      { seq: 3, type: 'RUN_COMPLETED', payload: {} },
    ])
    const ma = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'diff_extract' } })

    first.serverClosed()
    await flushPromises()

    expect(ma.status.value).toBe('completed')
    // 只补 lastSeq 之后的，已放过的 seq 1 不重复
    expect(ma.events.value.map(e => e.seq)).toEqual([1, 2, 3])
    expect(ma.currentNode.value).toBe('test_scope')
    await vi.advanceTimersByTimeAsync(120000)
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(mocks.mintSseTicket).toHaveBeenCalledTimes(1)
  })

  it('已结束但事件流里缺收尾那一条（老会话）：按会话信息收尾', async () => {
    // 2026-12-16 角色复测：DB 已 DONE 但事件流缺 RUN_COMPLETED
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'DONE' })
    mocks.getMergeAnalysisSessionEvents.mockResolvedValue([{ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'test_scope' } }])
    const ma = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ma.status.value).toBe('completed')
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('结论等人确认：切到确认面板', async () => {
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'WAITING_CONFIRM' })
    mocks.getMergeAnalysisSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'test_scope' } },
      { seq: 2, type: 'HITL_REQUIRED', payload: { nodeName: 'final_gate' } },
    ])
    const ma = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ma.status.value).toBe('waiting_confirm')
    expect(ma.events.value.map(e => e.type)).toEqual(['CHECKPOINT', 'HITL_REQUIRED'])
  })

  it('结论等人确认而事件流里没有确认门事件：按会话信息切到确认面板', async () => {
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'WAITING_CONFIRM' })
    const ma = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ma.status.value).toBe('waiting_confirm')
  })

  it('后端说运行失败 / 已中止：状态如实落到失败', async () => {
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'FAILED' })
    const a = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    expect(a.status.value).toBe('error')

    a.disconnect()
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'ABORTED' })
    const b = await setup()
    FakeEventSource.instances.at(-1)!.serverClosed()
    await flushPromises()
    expect(b.status.value).toBe('error')
  })

  it('收到了终态事件就不算「断了」：不查状态、不重连', async () => {
    const ma = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'RUN_COMPLETED', payload: {} })
    expect(ma.status.value).toBe('completed')
    first.onerror?.()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(60000)
    expect(mocks.getMergeAnalysisSession).not.toHaveBeenCalled()
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('流一开就被关：退避重试，到上限后如实报错，不死循环', async () => {
    const ma = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    FakeEventSource.closeImmediately = true
    // 每次退避 2s、4s … 最长 30s：把时间推够
    for (let i = 0; i < 40 && ma.status.value === 'running'; i++) {
      await vi.advanceTimersByTimeAsync(31000)
      await flushPromises()
    }
    expect(ma.status.value).toBe('error')
    const opened = FakeEventSource.instances.length
    await vi.advanceTimersByTimeAsync(120000)
    expect(FakeEventSource.instances.length).toBe(opened)
  })

  it('用户主动断开之后不再把流续上', async () => {
    const ma = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    ma.disconnect()
    await vi.advanceTimersByTimeAsync(60000)
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(ma.status.value).toBe('running')
  })

  it('对账进行中切到了别的会话：不再把旧会话的流续上', async () => {
    mocks.getMergeAnalysisSession.mockImplementationOnce(async () => {
      await new Promise(resolve => setTimeout(resolve, 1000))
      return { ...running }
    })
    const ma = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    mocks.getMergeAnalysisSession.mockResolvedValue({ ...running, status: 'DONE' })
    mocks.getMergeAnalysisSessionEvents.mockResolvedValue([])
    await ma.rejoin('m2')
    expect(ma.status.value).toBe('completed')
    await vi.advanceTimersByTimeAsync(60000)
    await flushPromises()
    expect(ma.sessionId.value).toBe('m2')
    expect(FakeEventSource.instances).toHaveLength(1)
  })
})
