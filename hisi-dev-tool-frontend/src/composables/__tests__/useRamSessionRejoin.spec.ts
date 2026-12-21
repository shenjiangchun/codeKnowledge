/**
 * useRamSession 重进会话（rejoin：刷新页面、点「生成技术方案」）：按历史事件认出还挂着的澄清 / 人工门时，
 * 只认没回答的请求。
 *
 * 2026-12-21 真实栈（docs/23 §8.8）：校验门「确认接受」之后点「生成技术方案」会重进会话。RAM 的收尾事件不落库
 * （流上临场补发），倒着扫事件会扫回那条已经答过的 HITL_REQ，「校验未通过，需要返工」在技术方案生成时又弹了一次。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    getRamSession: vi.fn(),
    getRamSessionEvents: vi.fn(),
    mintSseTicket: vi.fn(),
  },
}))
// @/utils/request 会拉起路由等一串模块，这里用不上
vi.mock('@/utils/request', () => ({ default: { get: vi.fn(), post: vi.fn() } }))
vi.mock('@/api/ram', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/ram')>()),
  getRamSession: mocks.getRamSession,
  getRamSessionEvents: mocks.getRamSessionEvents,
}))
vi.mock('@/api/sse-ticket', () => ({
  mintSseTicket: mocks.mintSseTicket,
  ticketPathOf: (url: string) => url.replace(/^https?:\/\/[^/]+/i, '').split(/[?#]/)[0],
  withTicket: (url: string, ticket: string) => `${url}${url.includes('?') ? '&' : '?'}ticket=${ticket}`,
}))

class FakeEventSource {
  static instances: FakeEventSource[] = []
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
  }
  close() { this.readyState = FakeEventSource.CLOSED }
}

type Session = ReturnType<typeof import('../useRamSession').useRamSession>
let session: Session | undefined
/** 一个全新的 composable（页面刚打开时的样子） */
async function fresh(): Promise<Session> {
  const { useRamSession } = await import('../useRamSession')
  session = useRamSession()
  return session
}

type Ev = { seq: number; type: string; payload?: Record<string, unknown> }

/** 校验门的事件载荷：末尾校验第 2 次仍没过，带着阻塞项停在人工门 */
const GATE: Ev = {
  seq: 30,
  type: 'HITL_REQ',
  payload: {
    nodeName: 'verify',
    kind: 'verify_rework',
    title: '校验未通过，需要返工',
    blockers: ['Low change coverage: 33% of methods_to_modify covered'],
    attempt: 2,
    autoReworkDone: true,
  },
}
const GATE_ANSWERED: Ev[] = [
  { seq: 29, type: 'CHECKPOINT', payload: { nodeName: 'verify' } },
  GATE,
  { seq: 31, type: 'HITL_RES', payload: { nodeName: 'verify', action: 'approve' } },
  { seq: 32, type: 'CHECKPOINT', payload: { nodeName: 'tech_plan' } },
]
const running = { status: 'RUNNING', currentSeq: 32, clarifyPending: false, hitlPending: false }

describe('useRamSession：重进会话时只认还没回答的澄清 / 人工门', () => {
  beforeEach(() => {
    vi.spyOn(console, 'info').mockImplementation(() => {})
    FakeEventSource.instances = []
    vi.stubGlobal('EventSource', FakeEventSource)
    mocks.mintSseTicket.mockReset().mockResolvedValue('tk-1')
    mocks.getRamSession.mockReset().mockResolvedValue({ ...running })
    mocks.getRamSessionEvents.mockReset().mockResolvedValue(GATE_ANSWERED)
  })
  afterEach(() => {
    session?.disconnect()
    session = undefined
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('校验门已确认接受：点「生成技术方案」重进会话，不再挂上「校验未通过，需要返工」', async () => {
    const ram = await fresh()
    // DraftPage.onTriggerTechPlan：触发技术方案后先把状态置回运行中，再从 nextSeq 之后重进
    ram.status.value = 'running'
    await ram.rejoin('s1', 31)
    await flushPromises()

    expect(ram.hitlGate.value).toBeNull()
    expect(ram.hitlSchema.value).toBeNull()
    expect(ram.status.value).toBe('running')
    // 历史事件照常放进来，流从最后一条之后续上
    expect(ram.events.value.map(e => e.seq)).toEqual([29, 30, 31, 32])
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(FakeEventSource.instances[0].url).toContain('/ram/sessions/s1/stream?afterSeq=32')
  })

  it('校验门已确认接受、会话已结束：刷新页面不再弹门，状态是已完成', async () => {
    mocks.getRamSession.mockResolvedValue({ ...running, status: 'DONE' })
    const ram = await fresh()
    await ram.rejoin('s1', 0)
    await flushPromises()

    expect(ram.hitlGate.value).toBeNull()
    expect(ram.hitlSchema.value).toBeNull()
    expect(ram.status.value).toBe('completed')
    expect(FakeEventSource.instances).toHaveLength(0)
  })

  it('校验门还挂着（没人答复）：重进会话照常认出它，状态是待确认', async () => {
    const pending: Ev[] = [
      { seq: 23, type: 'HITL_REQ', payload: { nodeName: 'implement', output: { biz_plan: '…' } } },
      { seq: 24, type: 'HITL_RES', payload: { nodeName: 'implement', action: 'approve' } },
      { seq: 29, type: 'CHECKPOINT', payload: { nodeName: 'verify' } },
      GATE,
    ]
    mocks.getRamSessionEvents.mockResolvedValue(pending)
    mocks.getRamSession.mockResolvedValue({
      status: 'WAITING_HITL', currentSeq: 30, clarifyPending: false, hitlPending: true, hitlGate: null,
    })
    const ram = await fresh()
    await ram.rejoin('s1', 0)
    await flushPromises()

    // 认出的是最后那条没答的（校验门），不是前面已经批准过的节点确认
    expect(ram.hitlSchema.value?.nodeName).toBe('verify')
    expect(ram.hitlGate.value?.kind).toBe('verify_rework')
    expect(ram.hitlGate.value?.blockers).toEqual(['Low change coverage: 33% of methods_to_modify covered'])
    expect(ram.hitlGate.value?.attempt).toBe(2)
    expect(ram.status.value).toBe('confirm')
    expect(FakeEventSource.instances).toHaveLength(0)
  })

  it('澄清已经回答过：重进会话不再把旧问题当成待澄清', async () => {
    mocks.getRamSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CLARIFY_REQ', payload: { nodeName: 'clarify', questions: ['目标用户是谁？'] } },
      { seq: 2, type: 'CLARIFY_RES', payload: { nodeName: 'clarify', answers: { q1: '内部员工' } } },
      { seq: 3, type: 'CHECKPOINT', payload: { nodeName: 'impact' } },
    ])
    const ram = await fresh()
    ram.status.value = 'running'
    await ram.rejoin('s1', 0)
    await flushPromises()

    expect(ram.clarifyQuestions.value).toBeNull()
    expect(ram.status.value).toBe('running')
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('澄清还挂着：重进会话照常带着问题，状态是待澄清', async () => {
    mocks.getRamSessionEvents.mockResolvedValue([
      { seq: 1, type: 'CLARIFY_REQUIRED', payload: { nodeName: 'clarify', questions: ['目标用户是谁？', '要不要兼容旧接口？'] } },
    ])
    mocks.getRamSession.mockResolvedValue({
      status: 'WAITING_CLARIFY', currentSeq: 1, clarifyPending: true, hitlPending: false,
    })
    const ram = await fresh()
    await ram.rejoin('s1', 0)
    await flushPromises()

    expect(ram.clarifyQuestions.value?.questions).toEqual(['目标用户是谁？', '要不要兼容旧接口？'])
    expect(ram.status.value).toBe('clarify')
    expect(FakeEventSource.instances).toHaveLength(0)
  })
})
