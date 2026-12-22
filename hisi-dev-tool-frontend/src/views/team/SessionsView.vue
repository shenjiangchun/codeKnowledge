<template>
  <div class="sessions">
    <TeamPageHeader title="任务"
      description="每一次智能体运行的完整对话与产出，按任务回看：谁发起、在哪台运行时上跑、每一步说了什么。" />

    <div class="session-layout">
      <div class="session-list" v-loading="loading">
        <div v-for="s in sessions" :key="String(s.id)" class="session-item"
             :class="{ active: activeTaskId === String(s.taskId) }"
             @click="openSession(s)">
          <el-tag size="small" :type="s.kind === 'cli' || s.kind === 'team' ? 'success' : 'info'">
            {{ s.kind === 'cli' ? 'CLI 运行' : s.kind === 'team' ? '智能体任务' : '平台' }}
          </el-tag>
          <div class="session-title" :title="s.title">{{ s.title || '（无标题）' }}</div>
          <div class="muted">{{ formatTime(s.createdAt) }}</div>
        </div>
        <el-empty v-if="!sessions.length && !loading" :image-size="90" description="还没有任务">
          <p class="empty-hint">把 issue 交给智能体运行后，这里会出现完整对话。</p>
          <el-button type="primary" plain @click="router.push('/team/agents')">去配置智能体</el-button>
        </el-empty>
      </div>

      <div class="session-detail">
        <template v-if="activeTaskId">
          <div class="detail-head">
            <!-- 人工门等待决策：任务已「成功」结束这一轮，但 issue 链停在门那里——状态位给人看的应该是「等待决策」 -->
            <el-tag v-if="waitingAtGate" size="small" type="warning">{{ taskInfo?.stage === 'answer' ? '答复追问' : '等待决策' }}</el-tag>
            <el-tag v-else size="small" :type="statusType(taskInfo?.status)">{{ statusLabel(taskInfo?.status) }}</el-tag>
            <span class="muted">任务 #{{ activeTaskId }}</span>
            <span class="spring" />
            <el-button size="small" @click="refresh" :loading="loading">刷新</el-button>
          </div>
          <el-alert v-if="taskInfo?.failureReason" type="error" :closable="false"
            :title="'失败原因：' + taskInfo.failureReason" class="mb" />
          <div class="timeline">
            <el-alert v-if="regressionLines.length" type="success" :closable="false" class="mb"
            :title="'回归结果：' + regressionLines.join('；')" />
          <div v-for="m in messages" :key="m.seq" class="tl-item" :class="m.type">
              <div class="tl-meta">
                <el-tag size="small" :type="m.type === 'system' ? 'info' : 'primary'" effect="plain">
                  {{ m.type === 'system' ? '系统' : m.type }}
                </el-tag>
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
import { computed, ref, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type TaskMessage, type TaskRow } from '@/api/team-ops'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

interface SessionLike { id: string; kind: string; title: string; taskId: string | null; createdAt: string }

const STATUS_LABEL: Record<string, string> = {
  queued: '排队中', dispatched: '已派发', running: '运行中', done: '已完成', succeeded: '成功', failed: '失败', cancelled: '已取消',
}
const STATUS_TYPE: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  queued: 'info', dispatched: 'warning', running: 'primary', done: 'success', succeeded: 'success', failed: 'danger', cancelled: 'info',
}

const router = useRouter()
const route = useRoute()
const sessions = ref<SessionLike[]>([])
const activeTaskId = ref('')
const messages = ref<TaskMessage[]>([])
/** 拍板 8（2026-12-18）：测试报告入口最小版——从转录里摘回归结果摘要（此前「测试结果在哪看」没有答案） */
const regressionLines = computed(() => {
  const out: string[] = []
  for (const m of messages.value) {
    const c = String(m.content ?? '')
    for (const line of c.split('\n')) {
      if (/用例\s*\d+\s*条|Tests run|回归[:：]/.test(line) && line.length < 120) {
        out.push(line.trim())
        if (out.length >= 3) return out
      }
    }
  }
  return out
})
const taskInfo = ref<TaskRow | null>(null)
const loading = ref(false)

/** 从 Issue 抽屉 / 首页带 ?task=任务id 过来：直接打开那个任务的对话 */
function wantedTask(): string {
  return typeof route.query.task === 'string' ? route.query.task : ''
}
// 已经在这个页面上时又带了别的 ?task= 过来（页面被 keep-alive 缓存，不会重新挂载）
watch(() => route.query.task, (now) => {
  if (typeof now !== 'string' || !now || now === activeTaskId.value) return
  activeTaskId.value = now
  loadSessions()
})

function statusLabel(status?: string) {
  return (status && STATUS_LABEL[status]) || status || '…'
}
function statusType(status?: string) {
  return (status && STATUS_TYPE[status]) || 'info'
}
/** 任务成功了但链停在人工门（或答复追问步）：决策人还在等着回复，不能显示「成功」。 */
const waitingAtGate = computed(() =>
  taskInfo.value?.status === 'succeeded' && (taskInfo.value?.stage === 'gate' || taskInfo.value?.stage === 'answer'))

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
  // 深链带来的任务先记下，加载完会话后直接打开它
  const wanted = wantedTask()
  if (wanted) activeTaskId.value = wanted
  try {
    const res = await fetch('/api/team/sessions', { headers: authHeader() }).then(r => r.json())
    sessions.value = (res.data ?? []).map((s: SessionLike) => ({
      id: String(s.id), kind: s.kind, title: s.title, taskId: s.taskId, createdAt: s.createdAt,
    }))
    // 团队链的智能体任务没有独立的会话行：转录在 /team/tasks/{id}/messages，这里把它们一起列出来
    // （排队 / 运行中的全部，再加最近 10 条已结束的——和首页卡片、运行托盘看的是同一批任务）
    try {
      const tasks = await teamOpsApi.listTasks()
      const running = (tasks || []).filter(t => ['queued', 'dispatched', 'running'].includes(String(t.status)))
      const done = (tasks || []).filter(t => !['queued', 'dispatched', 'running'].includes(String(t.status))).slice(0, 10)
      const teamRows: SessionLike[] = [...running, ...done].map(t => ({
        id: 'task-' + t.taskId,
        kind: 'team',
        title: [t.agentName || '智能体任务', t.stageLabel].filter(Boolean).join(' · ') || '智能体任务',
        taskId: String(t.taskId),
        createdAt: t.createdAt ?? '',
      }))
      sessions.value = [...teamRows, ...sessions.value]
    } catch { /* 任务列表拿不到不挡会话列表 */ }
    // 进来就打开最近一条，不让用户面对一页空白
    const current = sessions.value.find(s => String(s.taskId) === activeTaskId.value)
    if (current) {
      await openSession(current)
    } else if (wanted) {
      // 深链的任务在会话列表里找不到：直接取它的转录
      await loadMessages()
    } else {
      const target = sessions.value.find(s => s.taskId)
      if (target) await openSession(target)
    }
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
