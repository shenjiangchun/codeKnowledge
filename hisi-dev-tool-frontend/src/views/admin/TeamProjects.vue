<template>
  <div class="team-projects">
    <div class="page-header">
      <h2>项目接入</h2>
      <el-button v-if="isAdmin" type="primary" @click="openCreate">新建项目</el-button>
    </div>

    <el-table :data="projects" v-loading="loading" border stripe>
      <el-table-column prop="id" label="项目 ID" min-width="220" show-overflow-tooltip />
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column label="可见性" width="110">
        <template #default="{ row }">
          <el-tag :type="row.visibility === 'TEAM' ? 'success' : 'info'" size="small">
            {{ row.visibility === 'TEAM' ? '全员可见' : '仅成员' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="120" />
      <el-table-column label="操作" width="220">
        <template #default="{ row }">
          <el-button size="small" @click="openMembers(row)">成员管理</el-button>
          <el-button v-if="!isMemberOf(row)" size="small" type="primary" plain @click="handleApply(row)">
            申请加入
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 新建项目 -->
    <el-dialog v-model="createVisible" title="新建项目" width="480px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="项目名称">
          <el-input v-model="createForm.name" placeholder="项目名称" />
        </el-form-item>
        <el-form-item label="可见性">
          <el-radio-group v-model="createForm.visibility">
            <el-radio value="PRIVATE">仅成员（推荐）</el-radio>
            <el-radio value="TEAM">全体登录成员可见</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 成员管理 -->
    <el-dialog v-model="membersVisible" :title="`成员管理 — ${currentProject?.name ?? ''}`" width="640px">
      <div class="member-add" v-if="isAdmin">
        <el-input v-model="addUserId" placeholder="用户 ID" style="width: 120px" />
        <el-select v-model="addRole" style="width: 130px; margin: 0 8px">
          <el-option label="成员" value="MEMBER" />
          <el-option label="负责人" value="LEAD" />
        </el-select>
        <el-button type="primary" plain :loading="adding" @click="handleAddMember">任命</el-button>
      </div>
      <el-table :data="members" v-loading="membersLoading" border stripe size="small">
        <el-table-column prop="username" label="用户名" min-width="140" />
        <el-table-column label="角色" width="110">
          <template #default="{ row }">
            <el-tag :type="row.role === 'LEAD' ? 'warning' : 'info'" size="small">
              {{ row.role === 'LEAD' ? '负责人' : '成员' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 'APPROVED' ? 'success' : 'warning'" size="small">
              {{ row.status === 'APPROVED' ? '已加入' : '待审批' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" min-width="160">
          <template #default="{ row }">
            <template v-if="row.status === 'PENDING'">
              <el-button size="small" type="success" plain @click="handleApprove(row)">批准</el-button>
              <el-button size="small" type="danger" plain @click="handleDecline(row)">拒绝</el-button>
            </template>
            <template v-else>
              <el-button size="small" type="danger" plain @click="handleRemove(row)">移除</el-button>
            </template>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamApi, type TeamProject, type TeamMember } from '@/api/team'
import { useAuthStore } from '@/stores/auth'

const authStore = useAuthStore()
const isAdmin = authStore.isAdmin

const projects = ref<TeamProject[]>([])
const loading = ref(false)

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ name: '', visibility: 'PRIVATE' as 'PRIVATE' | 'TEAM' })

const membersVisible = ref(false)
const membersLoading = ref(false)
const currentProject = ref<TeamProject | null>(null)
const members = ref<TeamMember[]>([])
const addUserId = ref('')
const addRole = ref<'LEAD' | 'MEMBER'>('MEMBER')
const adding = ref(false)

/** 项目 id → 我的成员身份（null = 非成员，可申请）。 */
const myMembershipMap = ref<Record<string, TeamMember | null>>({})

async function loadProjects() {
  loading.value = true
  try {
    projects.value = await teamApi.listProjects()
    const map: Record<string, TeamMember | null> = {}
    await Promise.all(projects.value.map(async p => {
      try {
        map[p.id] = await teamApi.myMembership(p.id)
      } catch {
        map[p.id] = null
      }
    }))
    myMembershipMap.value = map
  } catch {
    ElMessage.error('加载项目列表失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  createForm.name = ''
  createForm.visibility = 'PRIVATE'
  createVisible.value = true
}

async function handleCreate() {
  if (!createForm.name.trim()) {
    ElMessage.warning('请输入项目名称')
    return
  }
  creating.value = true
  try {
    await teamApi.createProject({ name: createForm.name.trim(), visibility: createForm.visibility })
    ElMessage.success('项目已创建')
    createVisible.value = false
    await loadProjects()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    creating.value = false
  }
}

function isMemberOf(project: TeamProject) {
  return !!myMembershipMap.value[project.id]
}

async function handleApply(project: TeamProject) {
  try {
    await ElMessageBox.confirm(`申请加入「${project.name}」？负责人审批后生效。`, '申请加入', { type: 'info' })
  } catch {
    return
  }
  try {
    await teamApi.apply(project.id)
    ElMessage.success('申请已提交，等待负责人审批')
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '申请失败')
  }
}

async function openMembers(project: TeamProject) {
  currentProject.value = project
  membersVisible.value = true
  membersLoading.value = true
  try {
    members.value = await teamApi.listMembers(project.id)
  } catch {
    ElMessage.error('加载成员列表失败')
  } finally {
    membersLoading.value = false
  }
}

async function handleAddMember() {
  const userId = Number(addUserId.value)
  if (!userId || !currentProject.value) {
    ElMessage.warning('请输入用户 ID')
    return
  }
  adding.value = true
  try {
    await teamApi.addMember(currentProject.value.id, userId, addRole.value)
    ElMessage.success('已任命')
    addUserId.value = ''
    await openMembers(currentProject.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '任命失败')
  } finally {
    adding.value = false
  }
}

async function handleApprove(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.addMember(currentProject.value.id, member.userId, 'MEMBER')
    ElMessage.success(`已批准 ${member.username}`)
    await openMembers(currentProject.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '批准失败')
  }
}

async function handleDecline(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.removeMember(currentProject.value.id, member.userId)
    ElMessage.success(`已拒绝 ${member.username} 的申请`)
    await openMembers(currentProject.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '拒绝失败')
  }
}

async function handleRemove(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await ElMessageBox.confirm(`确认将 ${member.username} 移出项目？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await teamApi.removeMember(currentProject.value.id, member.userId)
    ElMessage.success('已移除')
    await openMembers(currentProject.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '移除失败')
  }
}

onMounted(loadProjects)
</script>

<style scoped>
.team-projects {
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

.member-add {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}
</style>
