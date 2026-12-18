import { defineStore } from 'pinia'
import { ref } from 'vue'
import { ramChatApi, type SessionSummary, type ChatEvent, type CreateSessionResponse } from '@/api/ramChat'

/**
 * 事件类型归一成大写。
 * 同一类事件有两种写法：WebSocket 实时推的是小写下划线（assistant_delta / checkpoint / turn_interrupted / error），
 * 历史事件接口给的是大写枚举名（ASSISTANT_DELTA / CHECKPOINT / …）。以前只认大写，
 * 而 appendEvent 只会被 WebSocket 调用——「正在输出」靠 WebSocket 永远置不上真，输入框里的「停止」按钮出不来。
 */
export function normalizeEventType(type: string | null | undefined): string {
  return (type ?? '').trim().toUpperCase()
}

export const useRamChatStore = defineStore('ramChat', () => {
  const sessions = ref<SessionSummary[]>([])
  const currentSessionId = ref<string | null>(null)
  const events = ref<ChatEvent[]>([])
  const loading = ref(false)
  const error = ref<string | null>(null)
  const isStreaming = ref(false)

  async function fetchSessions() {
    loading.value = true
    try {
      // axios 拦截器已解包，response 直接是数据对象
      const data = await ramChatApi.listSessions()
      sessions.value = data as unknown as SessionSummary[]
    } catch (e: unknown) {
      error.value = e instanceof Error ? e.message : String(e)
    } finally {
      loading.value = false
    }
  }

  async function createSession(projectPaths: string[], projectName: string) {
    const data = await ramChatApi.createSession({ projectPaths, projectName })
    const result = data as unknown as CreateSessionResponse
    await fetchSessions()
    currentSessionId.value = result.sessionId
    events.value = []
    return result
  }

  async function selectSession(sid: string) {
    currentSessionId.value = sid
    const data = await ramChatApi.getEvents(sid)
    events.value = data as unknown as ChatEvent[]
  }

  async function sendMessage(text: string) {
    if (!currentSessionId.value) return
    if (isStreaming.value) {
      await ramChatApi.injectMessage(currentSessionId.value, text)
    } else {
      await ramChatApi.sendMessage(currentSessionId.value, text)
    }
  }

  function appendEvent(event: ChatEvent) {
    // 大小写都认：WebSocket 推小写，历史事件接口给大写
    switch (normalizeEventType(event.type)) {
      case 'ASSISTANT_DELTA':
        isStreaming.value = true
        break
      // 一轮结束的三种方式：正常收尾、被打断、出错。出错也算结束——
      // 否则一轮失败后会一直停在「正在输出」，下一条消息会走错通道（被当成「插进当前这一轮」）
      case 'CHECKPOINT':
      case 'TURN_INTERRUPTED':
      case 'ERROR':
        isStreaming.value = false
        break
    }
    events.value.push(event)
  }

  async function interrupt() {
    if (!currentSessionId.value) return
    try {
      await ramChatApi.interruptTurn(currentSessionId.value)
    } catch (e: unknown) {
      console.error('[ramChatStore] interrupt failed', e)
    }
  }

  async function renameSession(sid: string, title: string) {
    await ramChatApi.renameSession(sid, title)
    await fetchSessions()
  }

  async function deleteSession(sid: string) {
    await ramChatApi.deleteSession(sid)
    if (currentSessionId.value === sid) {
      currentSessionId.value = null
      events.value = []
    }
    await fetchSessions()
  }

  return {
    sessions,
    currentSessionId,
    events,
    loading,
    error,
    isStreaming,
    fetchSessions,
    createSession,
    selectSession,
    sendMessage,
    appendEvent,
    interrupt,
    renameSession,
    deleteSession
  }
})
