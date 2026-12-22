<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  approveToolApproval,
  denyToolApproval,
  listPendingToolApprovals,
  type ToolApprovalItem,
} from '@/api/toolApprovals'

const items = ref<ToolApprovalItem[]>([])
const loading = ref(false)
const busy = ref<Set<number>>(new Set())

async function refresh(): Promise<void> {
  loading.value = true
  try {
    const resp = await listPendingToolApprovals()
    items.value = (resp as unknown as { items?: ToolApprovalItem[] }).items ?? []
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载工具审批失败')
  } finally {
    loading.value = false
  }
}

async function decide(id: number, approve: boolean): Promise<void> {
  if (busy.value.has(id)) return
  busy.value = new Set(busy.value).add(id)
  try {
    if (approve) {
      await approveToolApproval(id)
      ElMessage.success('已批准：下次同一工具同一参数的调用直接放行')
    } else {
      await denyToolApproval(id)
      ElMessage.success('已驳回')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '审批操作失败')
  } finally {
    const next = new Set(busy.value)
    next.delete(id)
    busy.value = next
  }
  await refresh()
}

onMounted(refresh)
</script>

<template>
  <div class="tool-approvals-view">
    <header class="topbar">
      <span class="title-text">工具审批</span>
      <el-tag type="info" size="small" effect="plain">ask / review 门禁拦下的写与执行类工具调用</el-tag>
      <div class="topbar-spacer" />
      <el-button :loading="loading" @click="refresh">刷新</el-button>
    </header>

    <el-empty v-if="!loading && items.length === 0" description="没有待批的工具调用" />
    <el-table v-else :data="items" style="width: 100%">
      <el-table-column prop="id" label="编号" width="80" />
      <el-table-column prop="tool" label="工具" width="160" />
      <el-table-column prop="sessionId" label="会话" min-width="200" show-overflow-tooltip />
      <el-table-column prop="fingerprint" label="参数指纹" min-width="200" show-overflow-tooltip />
      <el-table-column label="操作" width="220">
        <template #default="{ row }">
          <el-button type="success" size="small" :loading="busy.has(row.id)"
                     data-test="tool-approval-approve" @click="decide(row.id, true)">批准</el-button>
          <el-button type="danger" size="small" plain :loading="busy.has(row.id)"
                     data-test="tool-approval-deny" @click="decide(row.id, false)">驳回</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<style scoped>
.tool-approvals-view { padding: 16px; }
.topbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.topbar-spacer { flex: 1; }
.title-text { font-size: 16px; font-weight: 600; }
</style>
