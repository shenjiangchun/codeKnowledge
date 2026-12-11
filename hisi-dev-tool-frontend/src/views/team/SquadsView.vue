<template>
  <div class="squads">
    <div class="page-header">
      <h2>小队</h2>
      <el-select v-model="projectId" placeholder="选择项目" size="small" style="width: 280px" @change="load">
        <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="p.name" />
      </el-select>
      <el-button size="small" type="primary" :disabled="!projectId"
        :title="projectId ? '在当前项目下新建小队' : '请先在左侧选择项目——小队属于某个项目'" @click="openCreate">
        新建小队
      </el-button>
    </div>

    <el-alert v-if="!projectId" type="info" :closable="false" show-icon class="mb"
      title="小队属于项目：请先在上方选择项目，再创建小队（不是没有权限——root/项目负责人/管理员均可创建）。" />

    <el-empty v-if="!projectId" description="先选择项目" />
    <template v-else>
      <div v-for="s in rows" :key="String(s.id)" class="squad-card">
        <div class="squad-head">
          <b>{{ s.name }}</b>
          <span class="muted">成员 {{ s.memberIds.length }} 人</span>
          <span class="spring" />
          <el-button size="small" @click="openAddMember(s)">加成员</el-button>
          <el-button size="small" @click="openAssignIssue(s)">归属 issue</el-button>
          <el-button size="small" type="danger" @click="dissolve(s)">解散</el-button>
        </div>
        <div class="muted">成员 ID：{{ s.memberIds.join(', ') || '—' }}</div>
      </div>
      <el-empty v-if="!rows.length" description="暂无小队" />
    </template>

    <el-dialog v-model="createVisible" title="新建小队" width="420px">
      <el-form label-width="80px">
        <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="create">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="memberVisible" title="添加成员" width="420px">
      <el-form label-width="80px">
        <el-form-item label="用户 ID"><el-input v-model="memberForm.userId" placeholder="数字用户 ID" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="memberVisible = false">取消</el-button>
        <el-button type="primary" @click="addMember">添加</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="issueVisible" title="归属 issue 到小队" width="420px">
      <el-form label-width="80px">
        <el-form-item label="Issue ID"><el-input v-model="issueForm.issueId" placeholder="数字 issue ID" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="issueVisible = false">取消</el-button>
        <el-button type="primary" @click="assignIssue">归属</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type SquadRow } from '@/api/team-ops'
import { teamApi, type TeamProject } from '@/api/team'

const projects = ref<TeamProject[]>([])
const projectId = ref('')
const rows = ref<SquadRow[]>([])
const createVisible = ref(false)
const memberVisible = ref(false)
const issueVisible = ref(false)
const form = reactive({ name: '' })
const memberForm = reactive({ userId: '' })
const issueForm = reactive({ issueId: '' })
const activeSquad = ref<SquadRow | null>(null)

async function load() {
  try {
    rows.value = await teamOpsApi.listSquads(projectId.value)
  } catch {
    ElMessage.error('加载小队失败')
  }
}

function openCreate() {
  form.name = ''
  createVisible.value = true
}

async function create() {
  try {
    await teamOpsApi.createSquad(projectId.value, { name: form.name })
    ElMessage.success('已创建')
    createVisible.value = false
    await load()
  } catch {
    ElMessage.error('创建失败（重名或权限不足）')
  }
}

function openAddMember(s: SquadRow) {
  activeSquad.value = s
  memberForm.userId = ''
  memberVisible.value = true
}

async function addMember() {
  try {
    await teamOpsApi.addSquadMember(projectId.value, String(activeSquad.value!.id), Number(memberForm.userId))
    ElMessage.success('已添加')
    memberVisible.value = false
    await load()
  } catch {
    ElMessage.error('添加失败')
  }
}

function openAssignIssue(s: SquadRow) {
  activeSquad.value = s
  issueForm.issueId = ''
  issueVisible.value = true
}

async function assignIssue() {
  try {
    await teamOpsApi.assignIssueToSquad(projectId.value, String(activeSquad.value!.id), Number(issueForm.issueId))
    ElMessage.success('已归属')
    issueVisible.value = false
  } catch {
    ElMessage.error('归属失败')
  }
}

async function dissolve(s: SquadRow) {
  try {
    await ElMessageBox.confirm(`解散「${s.name}」？issue 归属将回落。`, '解散小队', { type: 'warning' })
    await teamOpsApi.dissolveSquad(projectId.value, String(s.id))
    await load()
  } catch { /* 取消 */ }
}

onMounted(async () => {
  try {
    projects.value = await teamApi.listProjects()
  } catch { /* 项目加载失败静默 */ }
})
</script>

<style scoped>
.squad-card { border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; padding: 12px 16px; margin-bottom: 10px; }
.mb { margin-bottom: 12px; }
.squad-head { display: flex; align-items: center; gap: 12px; margin-bottom: 6px; }
.spring { flex: 1; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
