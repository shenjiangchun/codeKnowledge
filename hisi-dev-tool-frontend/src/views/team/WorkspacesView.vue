<template>
  <div class="workspaces">
    <TeamPageHeader title="多工作区"
      description="工作区把若干团队项目圈成一组，作为分组维度（例如按事业部隔离）；能不能看到项目仍由项目自身的可见性决定。">
      <el-button v-if="isAdmin" size="small" type="primary" @click="openCreate">新建工作区</el-button>
    </TeamPageHeader>

    <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon class="mb"
      title="你可以查看工作区；新建、绑定项目、删除仅管理员可操作。" />

    <div v-for="w in rows" :key="String(w.id)" class="ws-card">
      <div class="ws-head">
        <b>{{ w.name }}</b>
        <span class="muted">项目 {{ projectMap[String(w.id)]?.length ?? 0 }} 个</span>
        <span class="spring" />
        <template v-if="isAdmin">
          <el-button size="small" @click="openBind(w)">绑定项目</el-button>
          <el-button size="small" type="danger" plain @click="remove(w)">删除</el-button>
        </template>
      </div>
      <div class="muted">项目：{{ (projectMap[String(w.id)] ?? []).map(pid => nameOf(pid) || pid.slice(0, 8)).join('、') || '—（点「绑定项目」把团队项目圈进来）' }}</div>
    </div>
    <el-empty v-if="!rows.length" :image-size="90" description="还没有工作区">
      <el-button v-if="isAdmin" type="primary" @click="openCreate">新建第一个工作区</el-button>
    </el-empty>

    <el-dialog v-model="createVisible" title="新建工作区" width="min(380px, 100vw - 32px)">
      <el-form label-position="top" @submit.prevent="create">
        <el-form-item label="名称">
          <el-input v-model="form.name" placeholder="如：交易平台线" autofocus @keyup.enter="create" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!form.name.trim()" @click="create">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="bindVisible" title="绑定项目到工作区" width="min(420px, 100vw - 32px)">
      <el-select v-model="bindProjectId" placeholder="选择团队项目" filterable style="width: 100%">
        <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="p.name" />
      </el-select>
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!bindProjectId" @click="bind">绑定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type WorkspaceRow } from '@/api/team-ops'
import { teamApi, type TeamProject } from '@/api/team'
import { useAuthStore } from '@/stores/auth'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)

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
    await teamOpsApi.createWorkspace(form.name.trim())
    createVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败（重名或权限不足）')
  }
}

function openBind(w: WorkspaceRow) {
  activeWorkspace.value = w
  bindProjectId.value = ''
  bindVisible.value = true
}

async function bind() {
  if (!activeWorkspace.value) return
  try {
    await teamOpsApi.bindProjectToWorkspace(String(activeWorkspace.value.id), bindProjectId.value)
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
.ws-card { border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; padding: 12px 16px; margin-bottom: 10px; background: var(--color-surface); }
.ws-head { display: flex; align-items: center; gap: 12px; margin-bottom: 6px; }
.spring { flex: 1; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
