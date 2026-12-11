<template>
  <div class="sessions">
    <div class="page-header">
      <h2>会话</h2>
      <span class="muted">本人发起的平台会话与运行时 CLI 会话</span>
    </div>

    <div class="session-layout">
      <div class="session-list">
        <div v-for="s in sessions" :key="String(s.id)" class="session-item"
             :class="{ active: activeTaskId === String(s.taskId) }"
             @click="openSession(s)">
          <el-tag size="small" :type="s.kind === 'cli' ? 'success' : 'info'">
            {{ s.kind === 'cli' ? 'CLI 运行' : '平台' }}
          </el-tag>
          <div class="session-title">{{ s.title }}</div>
          <div class="muted">{{ formatTime(s.createdAt) }}</div>
        </div>
        <el-empty v-if="!sessions.length && !loading" description="暂无会话" />
      </div>

      <div class="session-detail">
        <template v-if="activeTaskId">
          <div class="detail-head">
            <el-tag size="small">{{ taskInfo?.status ?? '…' }}</el-tag>
            <span class="muted">任务 #{{ activeTaskId }}</span>
            <el-button size="small" text @click="refresh" :loading="loading">刷新</el-button>
          </div>
          <div class="timeline">
            <div v-for="m in messages" :key="m.seq" class="tl-item" :class="m.type">
              <div class="tl-meta"><el-tag size="small" type="info">{{ m.type }}</el-tag>
                <span class="muted">#{{ m.seq }} {{ formatTime(m.createdAt) }}</span></div>
              <pre class="tl-content">{{ m.content }}</pre>
            </div>
            <el-empty v-if="!messages.length" description="暂无转录消息" />
          </div>
          <el-alert v-if="taskInfo?.failureReason" type="error" :closable="false"
            :title="'失败原因：' + taskInfo.failureReason" class="mb" />
        </template>
        <el-empty v-else description="选择左侧会话查看完整对话" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type TaskMessage, type TaskRow } from '@/api/team-ops'

interface SessionLike { id: string; kind: string; title: string; taskId: string | null; createdAt: string }

const sessions = ref<SessionLike[]>([])
const activeTaskId = ref('')
const messages = ref<TaskMessage[]>([])
const taskInfo = ref<TaskRow | null>(null)
const loading = ref(false)

function formatTime(ts: string | number) {
  return new Date(Number(ts) * 1000).toLocaleString('zh-CN')
}

async function loadSessions() {
  loading.value = true
  try {
    const res = await fetch('/api/team/sessions', { headers: authHeader() }).then(r => r.json())
    sessions.value = (res.data ?? []).map((s: any) => ({
      id: String(s.id), kind: s.kind, title: s.title, taskId: s.taskId, createdAt: s.createdAt,
    }))
  } catch {
    ElMessage.error('加载会话失败')
  } finally {
    loading.value = false
  }
}

function authHeader(): Record<string, string> {
  const t = localStorage.getItem('hisi-token') ?? ''
  return t ? { Authorization: 'Bearer ' + t } : {}
}

async function openSession(s: SessionLike) {
  if (!s.taskId) {
    ElMessage.info('该会话暂无任务转录')
    return
  }
  activeTaskId.value = String(s.taskId)
  await loadMessages()
}

async function loadMessages() {
  loading.value = true
  try {
    const res = await teamOpsApi.taskMessages(activeTaskId.value)
    messages.value = res.messages ?? []
    taskInfo.value = res.task
  } catch {
    ElMessage.error('转录加载失败')
  } finally {
    loading.value = false
  }
}

async function refresh() {
  await Promise.all([loadSessions(), loadMessages()])
}

onMounted(loadSessions)
</script>

<style scoped>
.session-layout { display: flex; gap: 16px; min-height: 480px; }
.session-list { width: 320px; flex-shrink: 0; border-right: 1px solid var(--color-border, #e5e7eb); padding-right: 12px; }
.session-item { padding: 10px 8px; border-radius: 6px; cursor: pointer; }
.session-item:hover { background: var(--color-bg-hover, #f3f4f6); }
.session-item.active { background: var(--color-bg-active, #eef2ff); }
.session-title { font-size: 14px; margin: 4px 0 2px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.session-detail { flex: 1; overflow-y: auto; }
.detail-head { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.tl-item { margin-bottom: 14px; }
.tl-meta { display: flex; align-items: center; gap: 8px; margin-bottom: 4px; }
.tl-content { margin: 0; padding: 8px 10px; background: var(--color-code-bg, #f6f8fa); border-radius: 6px; font-size: 12.5px; white-space: pre-wrap; word-break: break-all; }
.mb { margin-bottom: 12px; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
