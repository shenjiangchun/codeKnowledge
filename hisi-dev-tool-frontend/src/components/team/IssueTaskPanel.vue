<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { issueApi } from '@/api/issue'
import type { AgentItem } from '@/api/agent'
import { teamOpsApi, type RuntimeRow, type TaskRow } from '@/api/team-ops'
import {
  canCancelTask, canRetryTask, isTaskActive, queuedTaskHint, taskProgress, taskStatusLabel, taskStatusTagType,
} from '@/api/taskStatus'
import { notifyApiError } from '@/api/apiError'

/**
 * Issue 抽屉里的「智能体任务」区（v7 试用 F17 / P24 / F19）。
 * - 列出这条 issue 的智能体任务：状态中文、当前阶段、进度、失败原因
 * - 排队中的能取消，失败 / 已取消的能重试（口径在 api/taskStatus.ts）
 * - 有排队中 / 运行中的任务时每 5 秒轮询一次；抽屉关了（active=false）或组件卸载就停
 * - 「现在就交给智能体」：选一个智能体 + 可选一句话说明 → dispatch，成功后提示「已排队」
 */
const props = withDefaults(defineProps<{
  projectId: string
  issueId: string | number
  /** 抽屉打开着才轮询 */
  active?: boolean
  /** 能不能「交给智能体」（项目成员或管理员） */
  canDispatch?: boolean
  /** 不能时给用户看的原因 */
  dispatchDenied?: string
  agents?: AgentItem[]
}>(), { active: true, canDispatch: false, dispatchDenied: '', agents: () => [] })

const tasks = ref<TaskRow[]>([])
const loading = ref(false)
const failed = ref(false)
const runtimes = ref<RuntimeRow[]>([])
const busyId = ref<string | null>(null)
const router = useRouter()

/** 到「会话」页看这个任务的完整对话（那里按 ?task= 直接打开它） */
function openTranscript(task: TaskRow) {
  router.push({ path: '/team/sessions', query: { task: String(task.taskId) } })
}

const POLL_MS = 5000
let timer: ReturnType<typeof setTimeout> | null = null
let seq = 0

function stopPolling() {
  if (timer) clearTimeout(timer)
  timer = null
}

async function load(quiet = false) {
  const my = ++seq
  if (!quiet) loading.value = true
  try {
    const rows = await teamOpsApi.listTasks({ issueId: String(props.issueId) })
    if (my !== seq) return
    tasks.value = rows ?? []
    failed.value = false
  } catch {
    if (my !== seq) return
    // 轮询失败不清空已有内容；第一次就失败才提示
    if (!tasks.value.length) failed.value = true
  } finally {
    if (my === seq) loading.value = false
  }
  scheduleNext()
}

/** 有没结束的任务才继续轮询；抽屉关了就停 */
function scheduleNext() {
  stopPolling()
  if (!props.active) return
  if (!tasks.value.some(t => isTaskActive(t.status))) return
  timer = setTimeout(() => {
    if (props.active) load(true)
  }, POLL_MS)
}

watch(
  () => [props.issueId, props.active] as const,
  ([, active]) => {
    stopPolling()
    if (!active) return
    tasks.value = []
    load()
    if (!runtimes.value.length) {
      teamOpsApi.listRuntimes().then(r => { runtimes.value = r }).catch(() => { runtimes.value = [] })
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  seq++
  stopPolling()
})

const hasActive = computed(() => tasks.value.some(t => isTaskActive(t.status)))
const sorted = computed(() => [...tasks.value].sort((a, b) => Number(b.createdAt ?? 0) - Number(a.createdAt ?? 0)))

function agentName(task: TaskRow): string {
  if (task.agentId == null || task.agentId === '') return '默认智能体'
  // 后端在任务行上直接给了名字（2026-12-15）；老后端没给时才去智能体列表里对
  if (task.agentName) return task.agentName
  const hit = props.agents.find(a => String(a.id) === String(task.agentId))
  return hit?.name ?? `智能体 #${task.agentId}`
}

/** 排队原因里提到的执行位置：平台内置（或没绑运行时）返回 null */
function runtimeName(task: TaskRow): string | null {
  if (task.runtimeId == null || task.runtimeId === '') return null
  const hit = runtimes.value.find(r => String(r.id) === String(task.runtimeId))
  if (!hit || hit.location === 'platform') return null
  return hit.name
}

function hintOf(task: TaskRow): string {
  const queued = queuedTaskHint(task, runtimeName(task))
  if (queued) return queued
  if (task.failureReason) return task.failureReason
  return task.stageLabel ? `当前阶段：${task.stageLabel}` : ''
}

function formatTime(ts: number | string | null | undefined): string {
  if (!ts) return ''
  const n = Number(ts)
  if (!Number.isFinite(n)) return ''
  return new Date(n < 1e12 ? n * 1000 : n).toLocaleString()
}

async function cancel(task: TaskRow) {
  busyId.value = task.taskId
  try {
    await teamOpsApi.cancelTask(task.taskId)
    ElMessage.success(task.status === 'queued' ? '已取消' : '已请求取消，等执行位置停下')
    await load()
  } catch (err: unknown) {
    notifyApiError(err, '取消失败')
  } finally {
    busyId.value = null
  }
}

async function retry(task: TaskRow) {
  busyId.value = task.taskId
  try {
    await teamOpsApi.retryTask(task.taskId)
    ElMessage.success('已重新排队')
    await load()
  } catch (err: unknown) {
    notifyApiError(err, '重试失败')
  } finally {
    busyId.value = null
  }
}

// ── 现在就交给智能体 ──
const dispatching = ref(false)
const dispatch = ref<{ agentId: string; instruction: string }>({ agentId: '', instruction: '' })
const dispatchOpen = ref(false)

const dispatchReady = computed(() => props.canDispatch && Boolean(dispatch.value.agentId) && !dispatching.value)

async function doDispatch() {
  if (!dispatch.value.agentId) {
    ElMessage.warning('请先选择智能体')
    return
  }
  dispatching.value = true
  try {
    const res = await issueApi.dispatch(props.projectId, props.issueId, {
      agentId: dispatch.value.agentId,
      instruction: dispatch.value.instruction.trim() || undefined,
    })
    dispatch.value = { agentId: '', instruction: '' }
    dispatchOpen.value = false
    ElMessage.success(res?.status === 'queued' || !res?.status ? '已排队：任务已经出现在下面的「智能体任务」里' : `已交给智能体（${taskStatusLabel(res.status)}）`)
    await load()
  } catch (err: unknown) {
    notifyApiError(err, '派发失败')
  } finally {
    dispatching.value = false
  }
}
</script>

<template>
  <div class="task-panel">
    <!-- 现在就交给智能体 -->
    <div class="dispatch">
      <template v-if="!dispatchOpen">
        <el-button size="small" type="primary" plain :disabled="!canDispatch" :title="canDispatch ? '' : dispatchDenied" @click="dispatchOpen = true">
          现在就交给智能体
        </el-button>
        <span v-if="!canDispatch" class="muted">{{ dispatchDenied }}</span>
      </template>
      <template v-else>
        <div class="dispatch-line">
          <el-select v-model="dispatch.agentId" placeholder="选择智能体" style="width: 220px">
            <el-option v-for="a in agents" :key="String(a.id)" :value="String(a.id)" :label="a.name" />
            <template #empty><p class="picker-empty">还没有你能用的智能体：请管理员或项目负责人先到「智能体」页配置</p></template>
          </el-select>
          <el-input v-model="dispatch.instruction" placeholder="可选：一句话说明，例如「先补单测再改实现」" style="flex: 1; min-width: 160px" />
          <el-button size="small" type="primary" :loading="dispatching" :disabled="!dispatchReady" @click="doDispatch">交给智能体</el-button>
          <el-button size="small" text @click="dispatchOpen = false">取消</el-button>
        </div>
      </template>
    </div>

    <!-- 这条 issue 的智能体任务 -->
    <div v-loading="loading" class="task-list">
      <p v-if="failed" class="muted">智能体任务加载失败，稍后再打开这条 Issue 看看。</p>
      <p v-else-if="!loading && !sorted.length" class="muted">这条 Issue 还没有交给过智能体。</p>
      <div v-for="(t, idx) in sorted" :key="t.taskId" class="task-row">
        <div class="task-head">
          <el-tag :type="taskStatusTagType(t.status)" size="small">{{ taskStatusLabel(t.status) }}</el-tag>
          <b class="task-agent">{{ agentName(t) }}</b>
          <span v-if="t.stageLabel" class="muted">阶段：{{ t.stageLabel }}</span>
          <!-- 拍板 2（2026-12-18）：多个等待决策 run 并存时标明哪个是最新方案、确认回复对它生效 -->
          <el-tag v-if="t.stageLabel === '等待决策'" size="small" type="warning" effect="plain">
            {{ idx === 0 ? '最新方案 · 回复「确认」对它生效' : '已被新方案取代' }}
          </el-tag>
          <span class="spring" />
          <span class="muted">{{ formatTime(t.createdAt) }}</span>
        </div>
        <el-progress
          v-if="taskProgress(t) !== null && isTaskActive(t.status)"
          :percentage="taskProgress(t) ?? 0"
          :stroke-width="6"
        />
        <p v-if="hintOf(t)" class="task-hint" :class="{ bad: t.status === 'failed' }">{{ hintOf(t) }}</p>
        <div class="task-actions">
          <el-button size="small" text type="primary" @click="openTranscript(t)">查看对话</el-button>
          <el-button v-if="canCancelTask(t)" size="small" text type="danger" :loading="busyId === t.taskId" @click="cancel(t)">取消</el-button>
          <el-button v-if="canRetryTask(t)" size="small" text type="primary" :loading="busyId === t.taskId" @click="retry(t)">重试</el-button>
          <span v-if="hasActive" class="muted">每 5 秒自动刷新</span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.task-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.dispatch {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.dispatch-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  width: 100%;
}

.task-list {
  min-height: 24px;
}

.task-row {
  padding: 8px 10px;
  margin-bottom: 8px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
}

.task-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}

.task-agent {
  font-size: var(--fs-14);
}

.task-hint {
  margin: 4px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.task-hint.bad {
  color: var(--el-color-danger);
}

.task-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-top: 2px;
}

.spring {
  flex: 1;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.picker-empty {
  margin: 0;
  padding: 12px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}
</style>
