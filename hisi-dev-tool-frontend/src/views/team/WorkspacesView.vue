<template>
  <div class="workspaces">
    <div class="page-header">
      <h2>多工作区</h2>
      <el-button size="small" type="primary" @click="openCreate">新建工作区</el-button>
    </div>
    <el-alert type="info" :closable="false" show-icon class="mb"
      title="项目绑定到工作区作为分组维度；跨工作区隔离沿用项目可见性门（非成员不可见）。仅管理员可管理。" />

    <div v-for="w in rows" :key="String(w.id)" class="ws-card">
      <div class="ws-head">
        <b>{{ w.name }}</b>
        <span class="muted">项目 {{ projectMap[String(w.id)]?.length ?? 0 }} 个</span>
        <span class="spring" />
        <el-button size="small" @click="openBind(w)">绑定项目</el-button>
        <el-button size="small" type="danger" @click="remove(w)">删除</el-button>
      </div>
      <div class="muted">项目：{{ (projectMap[String(w.id)] ?? []).map(pid => nameOf(pid) || pid.slice(0, 8)).join('、') || '—' }}</div>
    </div>
    <el-empty v-if="!rows.length" description="暂无工作区" />

    <el-dialog v-model="createVisible" title="新建工作区" width="380px">
      <el-form label-width="60px">
        <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="create">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="bindVisible" title="绑定项目到工作区" width="420px">
      <el-select v-model="bindProjectId" placeholder="选择项目" style="width: 100%">
        <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="p.name" />
      </el-select>
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" @click="bind">绑定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type WorkspaceRow } from '@/api/team-ops'
import { teamApi, type TeamProject } from '@/api/team'

const rows = ref<WorkspaceRow[]>([])
const projects = ref<TeamProject[]>([])
const projectMap = ref<Record<string, string[]>>({})
const createVisible = ref(false)
const bindVisible = ref(false)
const bindProjectId = ref('')
const activeWorkspace = ref<WorkspaceRow | null>(null)
const form = reactive({ name: '' })

function nameOf(pid: string) {
  return projects.value.find(p => p.id === pid)?.name
}

async function load() {
  try {
    rows.value = await teamOpsApi.listWorkspaces()
    const map: Record<string, string[]> = {}
    for (const w of rows.value) {
      map[String(w.id)] = await teamOpsApi.workspaceProjects(String(w.id))
    }
    projectMap.value = map
  } catch {
    ElMessage.error('加载失败')
  }
}

function openCreate() {
  form.name = ''
  createVisible.value = true
}

async function create() {
  try {
    await teamOpsApi.createWorkspace(form.name)
    createVisible.value = false
    await load()
  } catch {
    ElMessage.error('创建失败（重名或权限不足）')
  }
}

function openBind(w: WorkspaceRow) {
  activeWorkspace.value = w
  bindProjectId.value = ''
  bindVisible.value = true
}

async function bind() {
  try {
    await teamOpsApi.bindProjectToWorkspace(String(activeWorkspace.value!.id), bindProjectId.value)
    bindVisible.value = false
    await load()
  } catch {
    ElMessage.error('绑定失败')
  }
}

async function remove(w: WorkspaceRow) {
  try {
    await ElMessageBox.confirm(`删除工作区「${w.name}」？项目归属将回落。`, '删除', { type: 'warning' })
    await teamOpsApi.deleteWorkspace(String(w.id))
    await load()
  } catch { /* 取消 */ }
}

onMounted(async () => {
  try {
    projects.value = await teamApi.listProjects()
  } catch { /* 静默 */ }
  await load()
})
</script>

<style scoped>
.mb { margin-bottom: 12px; }
.ws-card { border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; padding: 12px 16px; margin-bottom: 10px; }
.ws-head { display: flex; align-items: center; gap: 12px; margin-bottom: 6px; }
.spring { flex: 1; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
