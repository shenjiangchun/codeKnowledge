/**
 * useMergeAnalysisSession 的单飞排队位次（v6.0 T1.5）：
 * 触发响应带位次；排队中轮询会话信息刷新位次；轮到自己执行后位次让位给执行进度。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

// ---------------------------------------------------------------------------
// EventSource stub
// ---------------------------------------------------------------------------

class FakeEventSource {
  static instances: FakeEventSource[] = []
  static CONNECTING = 0
  static OPEN = 1
  static CLOSED = 2

  readonly url: string
  readyState: number = FakeEventSource.OPEN
  onmessage: ((ev: MessageEvent) => void) | null = null
  onerror: ((ev: Event) => void) | null = null
  onopen: ((ev: Event) => void) | null = null

  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
  }

  emit(payload: Record<string, unknown>): void {
    this.onmessage?.({ data: JSON.stringify(payload) } as MessageEvent)
  }

  close(): void {
    this.readyState = FakeEventSource.CLOSED
  }
}

// Stub request module before composable import so the api modules pick up the mock.
vi.mock('@/utils/request', () => ({
  default: { get: vi.fn(), post: vi.fn() }
}))

import type { Mock } from 'vitest'
import request from '@/utils/request'
import { useMergeAnalysisSession } from '../useMergeAnalysisSession'

const get = vi.mocked(request.get) as unknown as Mock<(url: string) => Promise<unknown>>
const post = vi.mocked(request.post) as unknown as Mock<(url: string, data?: unknown) => Promise<unknown>>

/** 默认触发响应：排在第 3 位。 */
const defaultPost = async (url: string): Promise<unknown> => {
  if (url === '/merge-analysis/sessions') {
    return { sessionHandle: 'sid-queued', queuePosition: 3 }
  }
  if (url === '/auth/sse-ticket') {
    return { ticket: 'tk-test', expiresIn: 60 }
  }
  return {}
}

/** 触发响应里的位次（>1 才起轮询）。 */
function respondPosition(position: number): void {
  post.mockImplementation(async (url: string) =>
    url === '/merge-analysis/sessions'
      ? { sessionHandle: 'sid-x', queuePosition: position }
      : { ticket: 'tk-test', expiresIn: 60 })
}

/** 会话信息轮询依次返回给定位置；用完后重复最后一个。 */
function pollPositions(positions: number[]): void {
  get.mockImplementation(async (url: string) => {
    if (url.endsWith('/events')) return []
    return { status: 'RUNNING', currentNode: '', lastSeq: 0, queuePosition: positions.length > 1 ? positions.shift() : positions[0] }
  })
}

// Install global EventSource stub.
;(globalThis as unknown as { EventSource: typeof FakeEventSource }).EventSource =
  FakeEventSource as unknown as typeof FakeEventSource

describe('useMergeAnalysisSession — 单飞排队位次', () => {
  beforeEach(() => {
    FakeEventSource.instances = []
    vi.useFakeTimers()
    get.mockReset()
    post.mockReset()
    post.mockImplementation(defaultPost)
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('触发响应里的位次直接进入状态', async () => {
    const session = useMergeAnalysisSession()

    await session.start('C:\\proj', 'main', 'dev')

    expect(session.queuePosition.value).toBe(3)
  })

  it('排队中轮询会话信息刷新位次，轮到自己执行后停表', async () => {
    pollPositions([2, 1])
    const session = useMergeAnalysisSession()

    await session.start('C:\\proj', 'main', 'dev')
    expect(get).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(3000)
    expect(session.queuePosition.value).toBe(2)
    await vi.advanceTimersByTimeAsync(3000)
    expect(session.queuePosition.value).toBe(1)
    // 位置到 1 即停表：再走两个周期也不该再请求
    await vi.advanceTimersByTimeAsync(6000)
    expect(get).toHaveBeenCalledTimes(2)
  })

  it('轮到自己执行（第 1 位）时不起轮询', async () => {
    respondPosition(1)

    const session = useMergeAnalysisSession()
    await session.start('C:\\proj', 'main', 'dev')
    await vi.advanceTimersByTimeAsync(9000)

    expect(session.queuePosition.value).toBe(1)
    expect(get).not.toHaveBeenCalled()
  })

  it('自己的事件一到，排队提示让位给执行进度', async () => {
    pollPositions([3])
    const session = useMergeAnalysisSession()
    await session.start('C:\\proj', 'main', 'dev')

    FakeEventSource.instances[0].emit({ seq: 1, type: 'USER_MSG', payload: {} })

    expect(session.queuePosition.value).toBe(0)
    expect(session.status.value).toBe('running')
    await vi.advanceTimersByTimeAsync(9000)
    expect(get).not.toHaveBeenCalled()
  })

  it('排队中会话失败：位次清零、不再轮询', async () => {
    const session = useMergeAnalysisSession()
    await session.start('C:\\proj', 'main', 'dev')

    FakeEventSource.instances[0].emit({ seq: 1, type: 'RUN_FAILED', payload: {} })

    expect(session.status.value).toBe('error')
    expect(session.queuePosition.value).toBe(0)
    await vi.advanceTimersByTimeAsync(9000)
    expect(get).not.toHaveBeenCalled()
  })

  it('回到还在排队的会话（刷新页面/驳回重跑）：按会话信息恢复位次并继续前进', async () => {
    pollPositions([2, 1])
    const session = useMergeAnalysisSession()

    await session.rejoin('sid-queued')

    expect(session.status.value).toBe('running')
    expect(session.queuePosition.value).toBe(2)
    // 驳回重跑重新入队后，位次随轮询前进
    await vi.advanceTimersByTimeAsync(3000)
    expect(session.queuePosition.value).toBe(1)
  })
})
