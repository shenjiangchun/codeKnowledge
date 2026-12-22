<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  approvePlan,
  denyPlan,
  listPendingPlans,
  type PlanItem,
} from '@/api/plans'

const items = ref<PlanItem[]>([])
const loading = ref(false)
const busy = ref<Set<number>>(new Set())

async function refresh(): Promise<void> {
  loading.value = true
  try {
    const resp = await listPendingPlans()
    items.value = (resp as unknown as { items?: PlanItem[] }).items ?? []
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载计划审批失败')
  } finally {
    loading.value = false
  }
}

async function approve(id: number): Promise<void> {
  if (busy.value.has(id)) return
  busy.value = new Set(busy.value).add(id)
  try {
    await approvePlan(id)
    ElMessage.success('已批准')
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '审批操作失败')
  } finally {
    const next = new Set(busy.value)
    next.delete(id)
    busy.value = next
  }
  await refresh()
}

async function reject(id: number): Promise<void> {
  let reason = ''
  try {
    reason = (await ElMessageBox.prompt('驳回理由（供智能体返工参考）：', '驳回计划', {
      confirmButtonText: '驳回',
      cancelButtonText: '取消',
      inputType: 'textarea',
    })).value ?? ''
  } catch {
    return
  }
  if (busy.value.has(id)) return
  busy.value = new Set(busy.value).add(id)
  try {
    await denyPlan(id, reason)
    ElMessage.success('已驳回')
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '审批操作失败')
  } finally {
    const next = new Set(busy.value)
    next.delete(id)
    busy.value = next
  }
  await refresh()
}

function prettyJson(raw: string | null): string {
  if (!raw) return '—'
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    return raw
  }
}

onMounted(refresh)
</script>

<template>
  <div class="plans-view">
    <header class="topbar">
      <span class="title-text">计划审批</span>
      <el-tag type="info" size="small" effect="plain">智能体提交的可审实施方案（plan_submit 工具）</el-tag>
      <div class="topbar-spacer" />
      <el-button :loading="loading" @click="refresh">刷新</el-button>
    </header>

    <el-empty v-if="!loading && items.length === 0" description="没有待批的计划" />
    <div v-for="item in items" :key="item.id" class="plan-card">
      <div class="plan-meta">
        <el-tag size="small">v{{ item.version }}</el-tag>
        <span class="muted">会话 {{ item.sessionId }}</span>
        <span class="muted">{{ formatTime(item.createdAt) }}</span>
        <div class="spacer" />
        <el-button type="success" size="small" :loading="busy.has(item.id)"
                   data-test="plan-approve" @click="approve(item.id)">批准</el-button>
        <el-button type="danger" size="small" plain :loading="busy.has(item.id)"
                   data-test="plan-reject" @click="reject(item.id)">驳回</el-button>
      </div>
      <pre class="plan-md">{{ item.planMd }}</pre>
      <div v-if="item.stepsJson" class="plan-extra">
        <div class="extra-title">步骤清单</div>
        <pre>{{ prettyJson(item.stepsJson) }}</pre>
      </div>
      <div v-if="item.goalJson" class="plan-extra">
        <div class="extra-title">验收标准（含证据）</div>
        <pre>{{ prettyJson(item.goalJson) }}</pre>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
function formatTime(ts: number | null | undefined): string {
  if (!ts) return ''
  const d = new Date(ts * 1000)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}
export default { name: 'PlansView' }
</script>

<style scoped>
.plans-view { padding: 16px; }
.topbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.topbar-spacer { flex: 1; }
.title-text { font-size: 16px; font-weight: 600; }
.plan-card { border: 1px solid var(--el-border-color-light, #e4e7ed); border-radius: 6px; padding: 12px; margin-bottom: 12px; }
.plan-meta { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.plan-meta .spacer { flex: 1; }
.muted { color: var(--el-text-color-secondary, #909399); font-size: 12px; }
.plan-md { white-space: pre-wrap; word-break: break-all; margin: 0 0 8px; font-size: 13px; }
.plan-extra .extra-title { font-size: 13px; font-weight: 600; margin-bottom: 4px; }
.plan-extra pre { white-space: pre-wrap; word-break: break-all; font-size: 12px; margin: 0; color: var(--el-text-color-regular, #606266); }
</style>
