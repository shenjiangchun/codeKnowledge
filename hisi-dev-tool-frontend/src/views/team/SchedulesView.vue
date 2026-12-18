<template>
  <div class="schedules">
    <TeamPageHeader title="定时自动化"
      description="按时间自动发起分析、建图或修复：到点后平台自动创建任务，执行记录可回看。">
      <el-button v-if="isAdmin" size="small" type="primary" @click="openCreate">新建定时任务</el-button>
    </TeamPageHeader>

    <el-table :data="rows" v-loading="loading" border stripe>
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column prop="workKind" label="任务类型" width="110">
        <template #default="{ row }">
          {{ workKindLabel(row.workKind) }}
        </template>
      </el-table-column>
      <el-table-column prop="triggerKind" label="触发" width="90">
        <template #default="{ row }">{{ row.triggerKind === 'once' ? '一次性' : '周期' }}</template>
      </el-table-column>
      <el-table-column label="时间" min-width="180">
        <template #default="{ row }">{{ conditionLabel(row) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.active ? 'success' : 'info'">{{ row.active ? '启用' : '暂停' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="上次触发" width="170">
        <template #default="{ row }">{{ row.lastRunAt ? formatTime(row.lastRunAt) : '还没触发过' }}</template>
      </el-table-column>
      <el-table-column v-if="isAdmin" label="操作" width="220" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="toggle(row)">{{ row.active ? '暂停' : '恢复' }}</el-button>
          <el-button size="small" @click="openRuns(row)">记录</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" description="还没有定时任务">
          <el-button v-if="isAdmin" type="primary" @click="openCreate">新建第一个定时任务</el-button>
        </el-empty>
      </template>
    </el-table>

    <!-- issue 唤醒规则（F9）：这些规则按 issue 维护，这里一起列出来，能看出绑定哪个智能体、有没有触发过 -->
    <div class="wakeup-section" data-testid="schedules-wakeups">
      <div class="wakeup-head">
        <h3>issue 唤醒规则</h3>
        <p class="muted">在 issue 详情里添加：评论、状态变化、到点等条件触发时唤醒智能体。这里只读汇总，方便统一查看。</p>
      </div>
      <el-table :data="projectWakeups" v-loading="wakeupsLoading" border stripe size="small"
        :empty-text="currentProjectId ? '这个项目还没有唤醒规则' : '先选择一个团队项目'">
        <el-table-column label="issue" min-width="220">
          <template #default="{ row }">
            <el-link type="primary" @click="openIssueOf(row)">
              #{{ row.issueIdentifier }} {{ row.issueTitle }}
            </el-link>
          </template>
        </el-table-column>
        <el-table-column label="规则类型" width="130">
          <template #default="{ row }">{{ wakeupKindLabel(row.kind) }}</template>
        </el-table-column>
        <el-table-column label="绑定的智能体" min-width="140">
          <template #default="{ row }">{{ row.agentName || '默认智能体' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.active ? 'success' : 'info'">{{ row.active ? '启用' : '关闭' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="上次触发" width="170">
          <template #default="{ row }">{{ row.lastFiredAt ? formatTime(row.lastFiredAt) : '还没触发过' }}</template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="createVisible" title="新建定时任务" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="名称">
          <el-input v-model="form.name" placeholder="如：每天早上构建代码图谱" autofocus />
        </el-form-item>
        <el-form-item label="任务类型">
          <el-radio-group v-model="form.workKind">
            <el-radio-button value="analysis">分析</el-radio-button>
            <el-radio-button value="kg_build">建图</el-radio-button>
            <el-radio-button value="fix">修复</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="什么时候触发">
          <el-radio-group v-model="form.triggerKind" @change="onTriggerKindChange">
            <el-radio value="once">只跑一次</el-radio>
            <el-radio value="periodic">按周期重复</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.triggerKind === 'once'" label="触发时间">
          <el-date-picker
            v-model="form.timeValue"
            type="datetime"
            value-format="X"
            placeholder="选择日期和时间"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item v-else label="重复间隔">
          <el-select v-model="form.timeValue" style="width: 100%">
            <el-option v-for="o in INTERVALS" :key="o.value" :label="o.label" :value="String(o.value)" />
          </el-select>
        </el-form-item>
      </el-form>
      <p class="muted">时间按你这台电脑的时区。</p>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!form.name.trim() || !form.timeValue" @click="save">创建</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="runsVisible" :title="`执行记录 — ${activeSchedule?.name ?? ''}`" size="min(520px, 100vw - 32px)">
      <el-table :data="runs" size="small">
        <el-table-column prop="status" label="状态" width="100">
          <template #default="{ row }">{{ runStatusLabel(row.status) }}</template>
        </el-table-column>
        <el-table-column prop="note" label="备注" min-width="160" show-overflow-tooltip />
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
      </el-table>
      <el-empty v-if="!runs.length" :image-size="80" description="还没有执行记录" />
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { teamOpsApi, type ScheduleRow, type ScheduleRun, type ProjectWakeupRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import { wakeupKindLabel } from './wakeupText'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

/**
 * 定时自动化（v7.0 体验补全）：触发时间用日期时间选择器、周期用下拉，
 * 取代原先手填「Unix 秒 / 间隔秒数」；写操作仅管理员（成员只读）。
 * 下半页汇总 issue 唤醒规则（F9）：只读，从 issue 详情里维护。
 */
const authStore = useAuthStore()
const teamStore = useTeamStore()
const router = useRouter()
const isAdmin = computed(() => authStore.isAdmin)

const rows = ref<ScheduleRow[]>([])
const loading = ref(false)
const createVisible = ref(false)
const saving = ref(false)
const runsVisible = ref(false)
const runs = ref<ScheduleRun[]>([])
const activeSchedule = ref<ScheduleRow | null>(null)
const form = reactive({ name: '', workKind: 'analysis', triggerKind: 'once', timeValue: '' as string })

/** issue 唤醒规则（F9）：随当前团队项目加载 */
const projectWakeups = ref<ProjectWakeupRow[]>([])
const wakeupsLoading = ref(false)
const currentProjectId = computed(() => teamStore.currentId)

function openIssueOf(row: ProjectWakeupRow) {
  teamStore.requestOpenIssue(row.issueId)
  router.push('/team/issues')
}

const INTERVALS = [
  { value: 3600, label: '每小时' }, { value: 21600, label: '每 6 小时' }, { value: 86400, label: '每天' },
  { value: 604800, label: '每周' },
]

function formatTime(ts: string | number) {
  if (!ts) return '-'
  return new Date(Number(ts) * 1000).toLocaleString('zh-CN')
}

const WORK_KIND_LABEL: Record<string, string> = { analysis: '分析', kg_build: '建图', fix: '修复' }

function workKindLabel(kind: string) {
  return WORK_KIND_LABEL[kind] ?? kind
}

const RUN_STATUS_LABEL: Record<string, string> = {
  queued: '排队中', dispatched: '已派发', running: '运行中', done: '已完成', succeeded: '已完成',
  failed: '失败', cancelled: '已取消', skipped: '已跳过',
}

function runStatusLabel(status: string) {
  return RUN_STATUS_LABEL[String(status).toLowerCase()] ?? status
}

function humanSeconds(sec: number) {
  const hit = INTERVALS.find(o => o.value === sec)
  if (hit) return hit.label
  return sec >= 86400 ? `每 ${Math.round(sec / 86400)} 天` : sec >= 3600 ? `每 ${Math.round(sec / 3600)} 小时` : `每 ${Math.round(sec / 60)} 分钟`
}

function conditionLabel(row: ScheduleRow) {
  try {
    const c = JSON.parse(row.condition)
    if (row.triggerKind === 'once' && c.at) return formatTime(c.at) + ' 触发一次'
    if (c.intervalSeconds) return humanSeconds(Number(c.intervalSeconds))
  } catch { /* ignore */ }
  return row.condition
}

async function load() {
  loading.value = true
  try {
    rows.value = await teamOpsApi.listSchedules()
  } catch {
    ElMessage.error('加载失败')
  } finally {
    loading.value = false
  }
  loadWakeups()
}

async function loadWakeups() {
  if (!teamStore.currentId) {
    projectWakeups.value = []
    return
  }
  wakeupsLoading.value = true
  try {
    projectWakeups.value = await teamOpsApi.listProjectWakeups(teamStore.currentId)
  } catch {
    projectWakeups.value = []
  } finally {
    wakeupsLoading.value = false
  }
}

function openCreate() {
  form.name = ''
  form.triggerKind = 'once'
  form.timeValue = ''
  createVisible.value = true
}

/** 切换触发方式时换成对应的初值：一次性先不选时间，周期默认每天 */
function onTriggerKindChange(kind: string | number | boolean | undefined) {
  form.timeValue = kind === 'once' ? '' : String(INTERVALS[2].value)
}

async function save() {
  saving.value = true
  try {
    const condition = form.triggerKind === 'once'
      ? JSON.stringify({ at: Number(form.timeValue) })
      : JSON.stringify({ intervalSeconds: Number(form.timeValue) })
    await teamOpsApi.createSchedule({
      name: form.name.trim(), workKind: form.workKind, triggerKind: form.triggerKind, condition,
    })
    ElMessage.success('已创建')
    createVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败（仅管理员可操作）')
  } finally {
    saving.value = false
  }
}

async function toggle(row: ScheduleRow) {
  try {
    if (row.active) await teamOpsApi.pauseSchedule(row.id)
    else await teamOpsApi.resumeSchedule(row.id)
    await load()
  } catch {
    ElMessage.error('操作失败')
  }
}

async function openRuns(row: ScheduleRow) {
  activeSchedule.value = row
  runs.value = []
  runsVisible.value = true
  try {
    runs.value = await teamOpsApi.listScheduleRuns(row.id)
  } catch {
    ElMessage.error('加载记录失败')
  }
}

async function remove(row: ScheduleRow) {
  try {
    await ElMessageBox.confirm(`删除「${row.name}」？执行记录保留可查。`, '删除定时任务', { type: 'warning' })
    await teamOpsApi.deleteSchedule(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>

<style scoped>
.wakeup-section {
  margin-top: 24px;
}
.wakeup-head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 8px;
}
.wakeup-head h3 {
  margin: 0;
  font-size: 16px;
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
</style>
