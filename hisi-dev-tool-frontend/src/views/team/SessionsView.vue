<template>
  <div class="sessions">
    <TeamPageHeader title="任务会话"
      description="每一次智能体运行的完整对话与产出，按任务回看：谁发起、在哪台运行时上跑、每一步说了什么。" />

    <div class="session-layout">
      <div class="session-list" v-loading="loading">
        <div v-for="s in sessions" :key="String(s.id)" class="session-item"
             :class="{ active: activeTaskId === String(s.taskId) }"
             @click="openSession(s)">
          <el-tag size="small" :type="s.kind === 'cli' ? 'success' : 'info'">
            {{ s.kind === 'cli' ? 'CLI 运行' : '平台' }}
          </el-tag>
          <div class="session-title" :title="s.title">{{ s.title || '（无标题）' }}</div>
          <div class="muted">{{ formatTime(s.createdAt) }}</div>
        </div>
        <el-empty v-if="!sessions.length && !loading" :image-size="90" description="还没有会话">
          <p class="empty-hint">把 issue 交给智能体运行后，这里会出现完整对话。</p>
          <el-button type="primary" plain @click="router.push('/team/agents')">去配置智能体</el-button>
        </el-empty>
      </div>

      <div class="session-detail">
        <template v-if="activeTaskId">
          <div class="detail-head">
            <el-tag size="small" :type="statusType(taskInfo?.status)">{{ statusLabel(taskInfo?.status) }}</el-tag>
            <span class="muted">任务 #{{ activeTaskId }}</span>
            <span class="spring" />
            <el-button size="small" @click="refresh" :loading="loading">刷新</el-button>
          </div>
          <el-alert v-if="taskInfo?.failureReason" type="error" :closable="false"
            :title="'失败原因：' + taskInfo.failureReason" class="mb" />
          <div class="timeline">
            <div v-for="m in messages" :key="m.seq" class="tl-item" :class="m.type">
              <div class="tl-meta">
                <el-tag size="small" type="info">{{ m.type }}</el-tag>
                <span class="muted">#{{ m.seq }} {{ formatTime(m.createdAt) }}</span>
                <span v-if="m.outputTruncated" class="muted">（过长已截断）</span>
              </div>
              <pre class="tl-content">{{ m.content }}</pre>
            </div>
            <el-empty v-if="!messages.length && !loading" :image-size="80" description="这个任务还没有转录消息" />
          </div>
        </template>
        <el-empty v-else :image-size="80" description="点左侧会话查看完整对话" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type TaskMessage, type TaskRow } from '@/api/team-ops'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

interface SessionLike { id: string; kind: string; title: string; taskId: string | null; createdAt: string }

const STATUS_LABEL: Record<string, string> = {
  queued: '排队中', dispatched: '已派发', running: '运行中', done: '已完成', failed: '失败', cancelled: '已取消',
}
const STATUS_TYPE: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  queued: 'info', dispatched: 'warning', running: 'primary', done: 'success', failed: 'danger', cancelled: 'info',
}

const router = useRouter()
const sessions = ref<SessionLike[]>([])
const activeTaskId = ref('')
const messages = ref<TaskMessage[]>([])
const taskInfo = ref<TaskRow | null>(null)
const loading = ref(false)

function statusLabel(status?: string) {
  return (status && STATUS_LABEL[status]) || status || '…'
}
function statusType(status?: string) {
  return (status && STATUS_TYPE[status]) || 'info'
}

function formatTime(ts: string | number) {
  if (!ts) return '-'
  return new Date(Number(ts) * 1000).toLocaleString('zh-CN')
}

function authHeader(): Record<string, string> {
  const t = localStorage.getItem('hisi-token') ?? ''
  return t ? { Authorization: 'Bearer ' + t } : {}
}

async function loadSessions() {
  loading.value = true
  try {
    const res = await fetch('/api/team/sessions', { headers: authHeader() }).then(r => r.json())
    sessions.value = (res.data ?? []).map((s: SessionLike) => ({
      id: String(s.id), kind: s.kind, title: s.title, taskId: s.taskId, createdAt: s.createdAt,
    }))
    // 进来就打开最近一条，不让用户面对一页空白
    const current = sessions.value.find(s => String(s.taskId) === activeTaskId.value)
    const target = current ?? sessions.value.find(s => s.taskId)
    if (target) await openSession(target)
  } catch {
    ElMessage.error('加载会话失败')
  } finally {
    loading.value = false
  }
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
  await Promise.all([loadSessions(), activeTaskId.value ? loadMessages() : Promise.resolve()])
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
.session-detail { flex: 1; min-width: 0; overflow-y: auto; }
.detail-head { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.spring { flex: 1; }
.tl-item { margin-bottom: 14px; }
.tl-meta { display: flex; align-items: center; gap: 8px; margin-bottom: 4px; }
.tl-content { margin: 0; padding: 8px 10px; background: var(--color-code-bg, #f6f8fa); border-radius: 6px; font-size: 12.5px; white-space: pre-wrap; word-break: break-all; }
.mb { margin-bottom: 12px; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
.empty-hint { margin: 0 0 10px; font-size: var(--fs-12); color: var(--color-text-muted); }

@media (max-width: 720px) {
  .session-layout { flex-direction: column; }
  .session-list { width: 100%; border-right: 0; }
}
</style>
