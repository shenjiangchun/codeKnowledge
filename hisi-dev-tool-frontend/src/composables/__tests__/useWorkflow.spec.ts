import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import type { WorkflowEvent } from '@/types/workflow'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    startWorkflow: vi.fn(),
    getWorkflowStatus: vi.fn(),
    getWorkflowReport: vi.fn(),
    getWorkflowEvents: vi.fn(),
    mintSseTicket: vi.fn(),
  },
}))
vi.mock('@/api/workflow', () => ({
  startWorkflow: mocks.startWorkflow,
  getWorkflowStatus: mocks.getWorkflowStatus,
  getWorkflowReport: mocks.getWorkflowReport,
  getWorkflowEvents: mocks.getWorkflowEvents,
  workflowStreamUrl: (sid: string, afterSeq = 0) => `/api/v2/workflow/sessions/${sid}/stream?afterSeq=${afterSeq}`,
  submitWorkflowClarify: vi.fn(),
  submitWorkflowConfirm: vi.fn(),
  rerunWorkflowFromNode: vi.fn(),
  abortWorkflow: vi.fn(),
}))
vi.mock('@/api/sse-ticket', () => ({
  mintSseTicket: mocks.mintSseTicket,
  ticketPathOf: (url: string) => url.replace(/^https?:\/\/[^/]+/i, '').split(/[?#]/)[0],
  withTicket: (url: string, ticket: string) => `${url}&ticket=${ticket}`,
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
  emit(evt: { seq: number | string; type: string; payload?: Record<string, unknown> }) {
    this.readyState = FakeEventSource.OPEN
    this.onmessage?.({ data: JSON.stringify(evt) })
  }
}

let wrapper: VueWrapper | undefined
async function setup() {
  const seen: string[] = []
  const { useWorkflow } = await import('../useWorkflow')
  let wf!: ReturnType<typeof useWorkflow>
  const Comp = defineComponent({
    setup() {
      wf = useWorkflow({ workflowType: 'arch-deep-analysis', onEvent: evt => seen.push(`${evt.seq}:${evt.type}`) })
      return () => h('div')
    },
  })
  wrapper = mount(Comp)
  return { wf, seen }
}

const event = (seq: number, type: string, payload: Record<string, unknown> = {}): WorkflowEvent => ({ seq, type, payload })

describe('useWorkflow：事件流被服务端关掉之后', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeEventSource.instances = []
    FakeEventSource.closeImmediately = false
    vi.stubGlobal('EventSource', FakeEventSource)
    mocks.startWorkflow.mockReset().mockResolvedValue({ sessionId: 's1' })
    mocks.mintSseTicket.mockReset().mockImplementation(async () => `t${FakeEventSource.instances.length + 1}-fresh`)
    mocks.getWorkflowStatus.mockReset().mockResolvedValue({ status: 'RUNNING' })
    mocks.getWorkflowReport.mockReset().mockResolvedValue(null)
    mocks.getWorkflowEvents.mockReset().mockResolvedValue([])
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('运行还在跑：换一张新票据，从已收到的事件之后续上', async () => {
    const { wf } = await setup()
    await wf.start({})
    const first = FakeEventSource.instances[0]
    first.emit(event(1, 'NODE_START'))
    expect(first.url).toContain('afterSeq=0')

    first.serverClosed()
    await flushPromises()
    // 退避 2 秒后才续，不是立刻重连
    expect(FakeEventSource.instances).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(FakeEventSource.instances).toHaveLength(2)
    expect(FakeEventSource.instances[1].url).toContain('afterSeq=1')
    expect(FakeEventSource.instances[1].url).toContain('ticket=t2-fresh')
    expect(wf.status.value).toBe('running')
    // 续上的流收到后面的事件，照常处理
    FakeEventSource.instances[1].emit(event(2, 'NODE_COMPLETE'))
    expect(wf.events.value.map(e => e.seq)).toEqual([1, 2])
  })

  it('运行其实已经结束：补放断连期间的事件、取报告、收尾，不再重连', async () => {
    // 2026-12-20 真机：深度分析跑了 9 分钟，后端早已完成并给出 2 个问题，页面还停在运行中
    mocks.getWorkflowStatus.mockResolvedValue({ status: 'DONE' })
    mocks.getWorkflowReport.mockResolvedValue({ report: { issues: [{ title: '问题 1' }, { title: '问题 2' }] } })
    mocks.getWorkflowEvents.mockResolvedValue([
      event(1, 'NODE_START'), event(2, 'NODE_DELTA', { message: '分析完成，发现 2 个问题' }), event(3, 'NODE_COMPLETE'),
    ])
    const { wf, seen } = await setup()
    await wf.start({})
    const first = FakeEventSource.instances[0]
    first.emit(event(1, 'NODE_START'))
    expect(seen).toEqual(['1:NODE_START'])

    first.serverClosed()
    await flushPromises()

    expect(wf.status.value).toBe('completed')
    expect(wf.report.value).toEqual({ issues: [{ title: '问题 1' }, { title: '问题 2' }] })
    // 只补 lastSeq 之后的，已放过的 seq 1 不重复
    expect(seen).toEqual(['1:NODE_START', '2:NODE_DELTA', '3:NODE_COMPLETE'])
    expect(wf.events.value.map(e => e.seq)).toEqual([1, 2, 3])
    await vi.advanceTimersByTimeAsync(60000)
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(mocks.mintSseTicket).toHaveBeenCalledTimes(1)
  })

  it('后端说运行失败 / 已中止：状态如实落到失败 / 已中止', async () => {
    mocks.getWorkflowStatus.mockResolvedValue({ status: 'FAILED' })
    const a = await setup()
    await a.wf.start({})
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    expect(a.wf.status.value).toBe('error')

    mocks.getWorkflowStatus.mockResolvedValue({ status: 'ABORTED' })
    const b = await setup()
    await b.wf.start({})
    FakeEventSource.instances.at(-1)!.serverClosed()
    await flushPromises()
    expect(b.wf.status.value).toBe('aborted')
  })

  it('收到了终态事件就不算「断了」：不查状态、不重连', async () => {
    const { wf } = await setup()
    await wf.start({})
    const first = FakeEventSource.instances[0]
    first.emit(event(1, 'RUN_COMPLETED'))
    expect(wf.status.value).toBe('completed')
    // 浏览器随后关掉这条流（我们已 close 过，事件不会再来）；即使再来一次 error 也不该有动作
    first.onerror?.()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(60000)
    expect(mocks.getWorkflowStatus).not.toHaveBeenCalled()
    expect(FakeEventSource.instances).toHaveLength(1)
  })

  it('流一开就被关：退避重试，到上限后如实报错，不死循环', async () => {
    const { wf } = await setup()
    await wf.start({})
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    FakeEventSource.closeImmediately = true
    // 每次退避 2s、4s … 最长 30s：把时间推够
    for (let i = 0; i < 40 && wf.status.value === 'running'; i++) {
      await vi.advanceTimersByTimeAsync(31000)
      await flushPromises()
    }
    expect(wf.status.value).toBe('error')
    const opened = FakeEventSource.instances.length
    await vi.advanceTimersByTimeAsync(120000)
    expect(FakeEventSource.instances.length).toBe(opened)
  })

  it('用户主动断开之后不再把流续上', async () => {
    const { wf } = await setup()
    await wf.start({})
    FakeEventSource.instances[0].serverClosed()
    await flushPromises()
    wf.disconnect()
    await vi.advanceTimersByTimeAsync(60000)
    expect(FakeEventSource.instances).toHaveLength(1)
  })
})
