<template>
  <div class="agents">
    <div class="page-header">
      <h2>智能体</h2>
      <el-button type="primary" @click="openCreate">新建 Agent</el-button>
    </div>

    <el-table :data="agents" v-loading="loading" border stripe>
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column prop="owner" label="所有者" width="120" />
      <el-table-column prop="model" label="模型" width="140">
        <template #default="{ row }">{{ row.model ?? '默认' }}</template>
      </el-table-column>
      <el-table-column label="可见性" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="accessTag(row.access)">{{ accessLabel(row.access) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="maxConcurrent" label="并发上限" width="90" />
      <el-table-column label="指令" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ row.instructions ?? '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <el-button size="small" type="danger" plain @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="createVisible" title="新建 Agent" width="520px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="名称">
          <el-input v-model="form.name" placeholder="agent 名称" />
        </el-form-item>
        <el-form-item label="指令">
          <el-input v-model="form.instructions" type="textarea" :rows="3" placeholder="系统指令" />
        </el-form-item>
        <el-form-item label="模型">
          <el-input v-model="form.model" placeholder="留空用默认" />
        </el-form-item>
        <el-form-item label="可见性">
          <el-radio-group v-model="form.access">
            <el-radio value="OWNER">仅本人</el-radio>
            <el-radio value="PROJECT">项目内</el-radio>
            <el-radio value="TEAM">全团队</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="并发上限">
          <el-input-number v-model="form.maxConcurrent" :min="1" :max="16" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { agentApi, type AgentItem } from '@/api/agent'

const agents = ref<AgentItem[]>([])
const loading = ref(false)
const createVisible = ref(false)
const creating = ref(false)
const form = reactive({ name: '', instructions: '', model: '', access: 'OWNER', maxConcurrent: 1 })

async function load() {
  loading.value = true
  try {
    agents.value = await agentApi.list()
  } catch {
    ElMessage.error('加载 agent 列表失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.name = ''
  form.instructions = ''
  form.model = ''
  form.access = 'OWNER'
  form.maxConcurrent = 1
  createVisible.value = true
}

async function handleCreate() {
  if (!form.name.trim()) {
    ElMessage.warning('请输入名称')
    return
  }
  creating.value = true
  try {
    await agentApi.create({
      name: form.name.trim(),
      instructions: form.instructions || undefined,
      model: form.model || undefined,
      access: form.access,
      maxConcurrent: form.maxConcurrent
    })
    ElMessage.success('已创建')
    createVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    creating.value = false
  }
}

async function handleDelete(agent: AgentItem) {
  try {
    await ElMessageBox.confirm(`删除 agent「${agent.name}」？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await agentApi.remove(agent.id)
    ElMessage.success('已删除')
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function accessLabel(access: string) {
  return { OWNER: '仅本人', PROJECT: '项目内', TEAM: '全团队' }[access] ?? access
}

function accessTag(access: string): 'info' | 'warning' | 'success' {
  const map: Record<string, 'info' | 'warning' | 'success'> = { OWNER: 'info', PROJECT: 'warning', TEAM: 'success' }
  return map[access] ?? 'info'
}

onMounted(load)
</script>

<style scoped>
.agents {
  padding: 20px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 20px;
}

.page-header h2 {
  margin: 0;
  font-size: 18px;
}
</style>
