import { setActivePinia, createPinia } from 'pinia'
import { describe, expect, it, beforeEach, vi } from 'vitest'

vi.mock('@/api/ramChat', () => {
  return {
    ramChatApi: {
      createSession: vi.fn(),
      sendMessage: vi.fn(),
      injectMessage: vi.fn(),
      getEvents: vi.fn(),
      listSessions: vi.fn(),
      renameSession: vi.fn(),
      deleteSession: vi.fn(),
      interruptTurn: vi.fn()
    }
  }
})

import { ramChatApi, type ChatEvent } from '@/api/ramChat'
import { useRamChatStore, normalizeEventType } from '../ramChatStore'

function makeEvent(type: string, seq = 1): ChatEvent {
  return {
    id: seq,
    sessionId: 1,
    seq,
    type,
    payload: '{}',
    createdAt: Date.now()
  }
}

describe('useRamChatStore — in-turn injection wiring', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('sendMessage forwards the raw text to ramChatApi.sendMessage', async () => {
    const store = useRamChatStore()
    store.currentSessionId = 'sid-1'
    await store.sendMessage('hi')
    expect(ramChatApi.sendMessage).toHaveBeenCalledTimes(1)
    expect(ramChatApi.sendMessage).toHaveBeenCalledWith('sid-1', 'hi')
  })

  it('sendMessage routes to ramChatApi.injectMessage when isStreaming is true', async () => {
    const store = useRamChatStore()
    store.currentSessionId = 'sid-9'
    store.appendEvent(makeEvent('ASSISTANT_DELTA', 1))
    expect(store.isStreaming).toBe(true)

    await store.sendMessage('hello during stream')

    expect(ramChatApi.injectMessage).toHaveBeenCalledTimes(1)
    expect(ramChatApi.injectMessage).toHaveBeenCalledWith('sid-9', 'hello during stream')
    expect(ramChatApi.sendMessage).not.toHaveBeenCalled()
  })

  it('interrupt() calls ramChatApi.interruptTurn with the current sid', async () => {
    const store = useRamChatStore()
    store.currentSessionId = 'sid-42'
    await store.interrupt()
    expect(ramChatApi.interruptTurn).toHaveBeenCalledTimes(1)
    expect(ramChatApi.interruptTurn).toHaveBeenCalledWith('sid-42')
  })

  it('interrupt() is a no-op when there is no current session', async () => {
    const store = useRamChatStore()
    store.currentSessionId = null
    await expect(store.interrupt()).resolves.toBeUndefined()
    expect(ramChatApi.interruptTurn).not.toHaveBeenCalled()
  })

  it('appendEvent flips isStreaming based on event.type', () => {
    const store = useRamChatStore()
    expect(store.isStreaming).toBe(false)

    store.appendEvent(makeEvent('ASSISTANT_DELTA', 1))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('ASSISTANT_DELTA', 2))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('CHECKPOINT', 3))
    expect(store.isStreaming).toBe(false)

    store.appendEvent(makeEvent('ASSISTANT_DELTA', 4))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('TURN_INTERRUPTED', 5))
    expect(store.isStreaming).toBe(false)
  })

  // 回归：appendEvent 只会被 WebSocket 调用，而 WebSocket 推的是小写（assistant_delta / checkpoint …），
  // 以前只认大写，「正在输出」永远置不上真，输入框里的「停止」按钮出不来
  it('WebSocket 推的小写事件照样管用（assistant_delta 开始输出，checkpoint / turn_interrupted 结束）', () => {
    const store = useRamChatStore()
    store.appendEvent(makeEvent('user_msg', 1))
    expect(store.isStreaming).toBe(false)

    store.appendEvent(makeEvent('assistant_delta', 2))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('tool_result', 3))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('checkpoint', 4))
    expect(store.isStreaming).toBe(false)

    store.appendEvent(makeEvent('assistant_delta', 5))
    expect(store.isStreaming).toBe(true)
    store.appendEvent(makeEvent('turn_interrupted', 6))
    expect(store.isStreaming).toBe(false)
  })

  it('一轮出错也算结束：不会停在「正在输出」', () => {
    const store = useRamChatStore()
    store.appendEvent(makeEvent('assistant_delta', 1))
    expect(store.isStreaming).toBe(true)

    store.appendEvent(makeEvent('error', 2)) // WebSocket 的写法
    expect(store.isStreaming).toBe(false)

    store.appendEvent(makeEvent('ASSISTANT_DELTA', 3))
    store.appendEvent(makeEvent('ERROR', 4)) // 历史事件接口的写法
    expect(store.isStreaming).toBe(false)
  })

  it('WebSocket 说正在输出时发消息：走「插进当前这一轮」', async () => {
    const store = useRamChatStore()
    store.currentSessionId = 'sid-10'
    store.appendEvent(makeEvent('assistant_delta', 1))
    expect(store.isStreaming).toBe(true)

    await store.sendMessage('hello via websocket')

    expect(ramChatApi.injectMessage).toHaveBeenCalledWith('sid-10', 'hello via websocket')
    expect(ramChatApi.sendMessage).not.toHaveBeenCalled()
  })
})

describe('normalizeEventType：事件类型归一成大写', () => {
  it.each([
    ['assistant_delta', 'ASSISTANT_DELTA'],
    ['ASSISTANT_DELTA', 'ASSISTANT_DELTA'],
    ['Assistant_Delta', 'ASSISTANT_DELTA'],
    ['  checkpoint  ', 'CHECKPOINT'],
  ])('%s → %s', (input, expected) => {
    expect(normalizeEventType(input)).toBe(expected)
  })

  it('空值不会报错', () => {
    expect(normalizeEventType(undefined)).toBe('')
    expect(normalizeEventType(null)).toBe('')
    expect(normalizeEventType('')).toBe('')
  })
})
