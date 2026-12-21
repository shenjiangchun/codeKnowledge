/**
 * useRamSession 的事件流被服务端关掉之后：以 REST 为准对账（REST authoritative + SSE incremental），
 * 和架构分析（useWorkflow.spec.ts）同一条路。
 *
 * 2026-12-20 真机（最终轮体验验证 docs/23 §8.4）：需求分析的事件流断了以后页面直接报失败，后端却还在跑；
 * 架构分析那条路早已改成对账，这里补齐。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    startRamSession: vi.fn(),
    getRamSession: vi.fn(),
    getRamSessionEvents: vi.fn(),
    mintSseTicket: vi.fn(),
  },
}))
// @/utils/request 会拉起路由等一串模块，这里用不上
vi.mock('@/utils/request', () => ({ default: { get: vi.fn(), post: vi.fn() } }))
vi.mock('@/api/ram', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/ram')>()),
  startRamSession: mocks.startRamSession,
  getRamSession: mocks.getRamSession,
  getRamSessionEvents: mocks.getRamSessionEvents,
}))
vi.mock('@/api/sse-ticket', () => ({
  mintSseTicket: mocks.mintSseTicket,
  ticketPathOf: (url: string) => url.replace(/^https?:\/\/[^/]+/i, '').split(/[?#]/)[0],
  withTicket: (url: string, ticket: string) => `${url}${url.includes('?') ? '&' : '?'}ticket=${ticket}`,
}))

/** EventSource 的替身：能像服务端流到期那样先「自动重连中」再「彻底关闭」。 */
const errorEvent = { type: 'error' } as Event
class FakeEventSource {
  static instances: FakeEventSource[] = []
  /** 置为 true：新开的流在下一拍就被关（模拟一开就被拒） */
  static closeImmediately = false
  static readonly CONNECTING = 0
  static readonly OPEN = 1
  static readonly CLOSED = 2
  readyState = FakeEventSource.CONNECTING
  onmessage: ((e: { data: string }) => void) | null = null
  onerror: ((e: Event) => void) | null = null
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
    this.onerror?.(errorEvent)
    this.readyState = FakeEventSource.CLOSED
    this.onerror?.(errorEvent)
  }
  emit(evt: { seq: number | string; type: string; payload?: Record<string, unknown> }) {
    this.readyState = FakeEventSource.OPEN
    this.onmessage?.({ data: JSON.stringify(evt) })
  }
}

type Session = ReturnType<typeof import('../useRamSession').useRamSession>
let session: Session | undefined
async function setup(): Promise<Session> {
  const { useRamSession } = await import('../useRamSession')
  session = useRamSession()
  await session.start('加一个登录功能', '/tmp/proj')
  return session
}

const running = { status: 'RUNNING', currentSeq: 0, clarifyPending: false, hitlPending: false }

describe('useRamSession：事件流被服务端关掉之后', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.spyOn(console, 'info').mockImplementation(() => {})
    FakeEventSource.instances = []
    FakeEventSource.closeImmediately = false
    vi.stubGlobal('EventSource', FakeEventSource)
    mocks.startRamSession.mockReset().mockResolvedValue({ sessionId: 's1' })
    mocks.mintSseTicket.mockReset().mockImplementation(async () => `t${FakeEventSource.instances.length + 1}-fresh`)
    mocks.getRamSession.mockReset().mockResolvedValue({ ...running })
    mocks.getRamSessionEvents.mockReset().mockResolvedValue([])
  })
  afterEach(() => {
    session?.disconnect()
    session = undefined
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('运行还在跑：换一张新票据，从已收到的事件之后续上（不再直接报失败）', async () => {
    const ram = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'impact' } })
    expect(first.url).toContain('/ram/sessions/s1/stream?ticket=t1-fresh')

    first.serverClosed()
    await flushPromises()
    expect(ram.status.value).toBe('running')
    // 退避 2 秒后才续，不是立刻重连
    expect(FakeEventSource.instances).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(FakeEventSource.instances).toHaveLength(2)
    expect(FakeEventSource.instances[1].url).toContain('/ram/sessions/s1/stream?afterSeq=1')
    expect(FakeEventSource.instances[1].url).toContain('ticket=t2-fresh')
    // 续上的流收到后面的事件，照常处理
    FakeEventSource.instances[1].emit({ seq: '2', type: 'ASSISTANT_DELTA', payload: { text: '影响 3 个接口' } })
    expect(ram.events.value.map(e => e.seq)).toEqual([1, 2])
    expect(ram.status.value).toBe('running')
  })

  it('运行其实已经结束：补放断连期间的事件、收尾，不再重连', async () => {
    mocks.getRamSession.mockResolvedValue({ ...running, status: 'DONE', currentSeq: 3 })
    mocks.getRamSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'impact' } },
      { seq: 2, type: 'CHECKPOINT', payload: { nodeName: 'implement', usage: { tokens: 900, cost_usd: 0.02 } } },
      { seq: 3, type: 'RUN_COMPLETED', payload: {} },
    ])
    const ram = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'impact' } })

    first.serverClosed()
    await flushPromises()

    expect(ram.status.value).toBe('completed')
    // 只补 lastSeq 之后的，已放过的 seq 1 不重复；补放的事件同样计入用量
    expect(ram.events.value.map(e => e.seq)).toEqual([1, 2, 3])
    expect(ram.cost.value.tokens).toBe(900)
    await vi.advanceTimersByTimeAsync(120000)
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(mocks.mintSseTicket).toHaveBeenCalledTimes(1)
  })

  it('已结束但事件流里缺收尾那一条（老会话）：按会话信息收尾', async () => {
    // 2026-12-16 角色复测：DB 已 DONE 但事件流缺 RUN_COMPLETED
    mocks.getRamSession.mockResolvedValue({ ...running, status: 'DONE' })
    mocks.getRamSessionEvents.mockResolvedValue([{ seq: 1, type: 'CHECKPOINT', payload: { nodeName: 'verify' } }])
    const ram = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ram.status.value).toBe('completed')
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('后端说运行失败 / 已中止：状态如实落到失败 / 已中止', async () => {
    mocks.getRamSession.mockResolvedValue({ ...running, status: 'FAILED' })
    const a = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    expect(a.status.value).toBe('error')

    a.disconnect()
    mocks.getRamSession.mockResolvedValue({ ...running, status: 'ABORTED' })
    const b = await setup()
    FakeEventSource.instances.at(-1)!.serverClosed()
    await flushPromises()
    expect(b.status.value).toBe('aborted')
  })

  it('停在校验门：补放的人工门事件让页面切到确认面板，阻塞项和第几次校验都在', async () => {
    // 2026-12-20 真机：模型两次没过校验，链停在「校验未通过，待返工」；流断了以后这张卡出不来，页面报失败
    mocks.getRamSession.mockResolvedValue({
      status: 'WAITING_HITL', currentSeq: 2, clarifyPending: false, hitlPending: true, hitlNodeName: 'verify',
      hitlGate: { nodeName: 'verify', kind: 'verify_rework', blockers: ['Low change coverage: 33%'], attempt: 2 },
    })
    mocks.getRamSessionEvents.mockResolvedValue([
      { seq: 2, type: 'HITL_REQ', payload: { nodeName: 'verify', kind: 'verify_rework', blockers: ['Low change coverage: 33%'], attempt: 2 } },
    ])
    const ram = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ram.status.value).toBe('confirm')
    expect(ram.hitlSchema.value?.nodeName).toBe('verify')
    expect(ram.hitlGate.value).toMatchObject({ kind: 'verify_rework', blockers: ['Low change coverage: 33%'], attempt: 2 })
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('停在澄清：补放的澄清事件让页面切到澄清面板', async () => {
    mocks.getRamSession.mockResolvedValue({ ...running, clarifyPending: true, currentNode: 'clarify' })
    mocks.getRamSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CLARIFY_REQUIRED', payload: { questions: ['给谁用？'], nodeName: 'clarify' } },
    ])
    const ram = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ram.status.value).toBe('clarify')
    expect(ram.clarifyQuestions.value?.questions).toEqual(['给谁用？'])
  })

  it('停在人工门而事件流里没有那条事件：按会话信息里的门摘要兜底，别停在运行中', async () => {
    mocks.getRamSession.mockResolvedValue({
      status: 'WAITING_HITL', currentSeq: 1, clarifyPending: false, hitlPending: true, hitlNodeName: 'verify',
      hitlGate: { nodeName: 'verify', kind: 'verify_rework', blockers: ['接口没实现'], attempt: 1 },
    })
    mocks.getRamSessionEvents.mockResolvedValue([])
    const ram = await setup()

    FakeEventSource.instances[0].serverClosed()
    await flushPromises()

    expect(ram.status.value).toBe('confirm')
    expect(ram.hitlSchema.value?.nodeName).toBe('verify')
    expect(ram.hitlGate.value).toMatchObject({ kind: 'verify_rework', blockers: ['接口没实现'] })
  })

  it('收到了终态事件就不算「断了」：不查状态、不重连', async () => {
    const ram = await setup()
    const first = FakeEventSource.instances[0]
    first.emit({ seq: 1, type: 'RUN_COMPLETED', payload: {} })
    expect(ram.status.value).toBe('completed')
    first.onerror?.(errorEvent)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(60000)
    expect(mocks.getRamSession).not.toHaveBeenCalled()
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('浏览器一直在自动重连（没彻底关）：连续 11 次错误后关掉这条流去对账，不再直接报失败', async () => {
    const ram = await setup()
    const first = FakeEventSource.instances[0]
    for (let i = 0; i < 10; i++) first.onerror?.(errorEvent)
    await flushPromises()
    expect(mocks.getRamSession).not.toHaveBeenCalled()
    expect(ram.status.value).toBe('running')

    first.onerror?.(errorEvent)
    await flushPromises()
    expect(mocks.getRamSession).toHaveBeenCalledTimes(1)
    expect(first.readyState).toBe(FakeEventSource.CLOSED)
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    expect(FakeEventSource.instances).toHaveLength(2)
    expect(ram.status.value).toBe('running')
  })

  it('流一开就被关：退避重试，到上限后如实报错，不死循环', async () => {
    const ram = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    FakeEventSource.closeImmediately = true
    // 每次退避 2s、4s … 最长 30s：把时间推够
    for (let i = 0; i < 40 && ram.status.value === 'running'; i++) {
      await vi.advanceTimersByTimeAsync(31000)
      await flushPromises()
    }
    expect(ram.status.value).toBe('error')
    const opened = FakeEventSource.instances.length
    await vi.advanceTimersByTimeAsync(120000)
    expect(FakeEventSource.instances.length).toBe(opened)
  })

  it('用户主动断开之后不再把流续上', async () => {
    const ram = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    ram.disconnect()
    await vi.advanceTimersByTimeAsync(60000)
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(ram.status.value).toBe('running')
  })

  it('对账进行中用户中止了运行：不再把流续上', async () => {
    mocks.getRamSession.mockImplementation(async () => {
      await new Promise(resolve => setTimeout(resolve, 1000))
      return { ...running }
    })
    const ram = await setup()
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    await ram.abort()
    await vi.advanceTimersByTimeAsync(60000)
    await flushPromises()
    expect(ram.status.value).toBe('aborted')
    expect(FakeEventSource.instances).toHaveLength(1)
  })
})
