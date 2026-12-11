<template>
  <div class="schedules">
    <div class="page-header">
      <h2>定时自动化</h2>
      <el-button size="small" type="primary" @click="openCreate">新建定时任务</el-button>
    </div>

    <el-table :data="rows" v-loading="loading">
      <el-table-column prop="name" label="名称" min-width="150" />
      <el-table-column prop="workKind" label="任务类型" width="110">
        <template #default="{ row }">
          {{ workKindLabel(row.workKind) }}
        </template>
      </el-table-column>
      <el-table-column prop="triggerKind" label="触发" width="90">
        <template #default="{ row }">{{ row.triggerKind === 'once' ? '一次性' : '周期' }}</template>
      </el-table-column>
      <el-table-column label="条件" min-width="140">
        <template #default="{ row }">{{ conditionLabel(row) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.active ? 'success' : 'info'">{{ row.active ? '启用' : '暂停' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="上次触发" width="160">
        <template #default="{ row }">{{ row.lastRunAt ? formatTime(row.lastRunAt) : '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="220">
        <template #default="{ row }">
          <el-button size="small" @click="toggle(row)">{{ row.active ? '暂停' : '恢复' }}</el-button>
          <el-button size="small" @click="openRuns(row)">记录</el-button>
          <el-button size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="createVisible" title="新建定时任务" width="520px">
      <el-form label-width="90px">
        <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
        <el-form-item label="任务类型">
          <el-select v-model="form.workKind">
            <el-option value="analysis" label="分析" />
            <el-option value="kg_build" label="建图" />
            <el-option value="fix" label="修复" />
          </el-select>
        </el-form-item>
        <el-form-item label="触发方式">
          <el-radio-group v-model="form.triggerKind">
            <el-radio value="once">一次性</el-radio>
            <el-radio value="periodic">周期</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item :label="form.triggerKind === 'once' ? '触发时间(Unix秒)' : '间隔(秒)'">
          <el-input v-model="form.timeValue" placeholder="例：1799000000 或 3600" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">创建</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="runsVisible" title="执行记录" size="520px">
      <el-table :data="runs" size="small">
        <el-table-column prop="taskId" label="任务" width="80" />
        <el-table-column prop="status" label="状态" width="90" />
        <el-table-column prop="note" label="备注" min-width="140" />
        <el-table-column label="时间" width="160">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type ScheduleRow, type ScheduleRun } from '@/api/team-ops'

const rows = ref<ScheduleRow[]>([])
const loading = ref(false)
const createVisible = ref(false)
const saving = ref(false)
const runsVisible = ref(false)
const runs = ref<ScheduleRun[]>([])
const form = reactive({ name: '', workKind: 'analysis', triggerKind: 'once', timeValue: '' })

function formatTime(ts: string | number) {
  return new Date(Number(ts) * 1000).toLocaleString('zh-CN')
}

const WORK_KIND_LABEL: Record<string, string> = { analysis: '分析', kg_build: '建图', fix: '修复' }

function workKindLabel(kind: string) {
  return WORK_KIND_LABEL[kind] ?? kind
}

function conditionLabel(row: ScheduleRow) {
  try {
    const c = JSON.parse(row.condition)
    if (row.triggerKind === 'once' && c.at) return '于 ' + formatTime(c.at)
    if (c.intervalSeconds) return '每 ' + c.intervalSeconds + ' 秒'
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
}

function openCreate() {
  form.name = ''
  form.timeValue = ''
  createVisible.value = true
}

async function save() {
  saving.value = true
  try {
    const condition = form.triggerKind === 'once'
      ? JSON.stringify({ at: Number(form.timeValue) })
      : JSON.stringify({ intervalSeconds: Number(form.timeValue) })
    await teamOpsApi.createSchedule({
      name: form.name, workKind: form.workKind, triggerKind: form.triggerKind, condition,
    })
    ElMessage.success('已创建')
    createVisible.value = false
    await load()
  } catch {
    ElMessage.error('创建失败（仅管理员可操作）')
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
  try {
    runs.value = await teamOpsApi.listScheduleRuns(row.id)
    runsVisible.value = true
  } catch {
    ElMessage.error('加载记录失败')
  }
}

async function remove(row: ScheduleRow) {
  try {
    await ElMessageBox.confirm('删除后执行记录保留可查，确认？', '删除定时任务', { type: 'warning' })
    await teamOpsApi.deleteSchedule(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>
