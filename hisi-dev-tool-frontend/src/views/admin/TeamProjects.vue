<template>
  <div class="team-projects">
    <TeamPageHeader title="团队项目"
      description="团队项目管人、issue 和协作。在这里登记项目、管理成员；成员可以申请加入，由项目负责人批准。">
      <el-button v-if="isAdmin" type="primary" @click="openCreate">新建项目</el-button>
    </TeamPageHeader>

    <el-alert type="info" :closable="false" show-icon class="mb"
      title="团队项目 ≠ 顶栏的「分析项目」：前者管人和协作，后者是要分析的代码仓库（代码图谱、架构诊断的数据范围）。">
      <div class="alert-line">
        <span>第一次用：① 新建团队项目 → ②「成员管理」把同事加进来（没账号的先去「成员账号」页建号、发邀请链接）→ ③ 点「进入」切到这个项目，开始建 issue。</span>
        <el-button v-if="isAdmin" text type="primary" size="small" @click="router.push('/admin/users')">去建账号 / 邀请成员</el-button>
      </div>
    </el-alert>

    <el-table :data="projects" v-loading="loading" border stripe>
      <el-table-column label="项目" min-width="260">
        <template #default="{ row }">
          <div class="proj-name">
            <b>{{ row.name }}</b>
            <el-tag :type="row.visibility === 'TEAM' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.visibility === 'TEAM' ? '全员可见' : '仅成员' }}
            </el-tag>
          </div>
          <div class="proj-id" :title="row.id">{{ row.id }}</div>
        </template>
      </el-table-column>
      <el-table-column label="我的身份" width="110">
        <template #default="{ row }">
          <el-tag :type="myRoleTag(row)" size="small">{{ myRoleLabel(row) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="120" />
      <el-table-column label="操作" width="300">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="enter(row)">进入</el-button>
          <el-button size="small" @click="openMembers(row)">成员管理</el-button>
          <el-button v-if="!isMemberOf(row) && !isAdmin" size="small" @click="handleApply(row)">申请加入</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" :description="isAdmin ? '还没有团队项目——建第一个，再把同事加进来' : '还没有你能看到的团队项目'">
          <el-button v-if="isAdmin" type="primary" @click="openCreate">新建项目</el-button>
        </el-empty>
      </template>
    </el-table>

    <!-- 新建项目 -->
    <el-dialog v-model="createVisible" title="新建团队项目" width="480px" :close-on-click-modal="false">
      <el-form label-position="top" @submit.prevent="handleCreate">
        <el-form-item label="项目名称">
          <el-input v-model="createForm.name" placeholder="项目名称" autofocus @keyup.enter="handleCreate" />
        </el-form-item>
        <el-form-item label="谁能看到它">
          <el-radio-group v-model="createForm.visibility">
            <el-radio value="PRIVATE">仅成员（推荐）</el-radio>
            <el-radio value="TEAM">全体登录成员</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <p class="muted">建好后你自动成为这个项目的负责人，可以任命成员、建小队、指派 issue。</p>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 成员管理 -->
    <el-dialog v-model="membersVisible" :title="`成员管理 — ${currentProject?.name ?? ''}`" width="680px" @closed="clearMemberPicker">
      <div v-if="canManageCurrent" class="member-add">
        <UserPicker
          v-model="addUserId"
          class="member-picker"
          placeholder="输入姓名搜索要加的成员"
          :exclude-ids="members.map(m => String(m.userId))"
          exclude-label="已在项目"
        />
        <el-select v-model="addRole" style="width: 130px">
          <el-option label="成员" value="MEMBER" />
          <el-option label="负责人" value="LEAD" />
        </el-select>
        <el-button type="primary" plain :loading="adding" :disabled="!addUserId" @click="handleAddMember">任命</el-button>
      </div>
      <p v-else class="muted">只有项目负责人和管理员可以任命成员；同事申请加入后会出现在下方待审批。</p>
      <el-table :data="members" v-loading="membersLoading" border stripe size="small">
        <el-table-column prop="username" label="用户名" min-width="160">
          <template #default="{ row }"><span class="member-cell"><UserAvatar :name="row.username" :size="20" />{{ row.username }}</span></template>
        </el-table-column>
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
        <el-table-column label="操作" min-width="170">
          <template #default="{ row }">
            <template v-if="canManageCurrent">
              <template v-if="row.status === 'PENDING'">
                <el-button size="small" type="success" plain @click="handleApprove(row)">批准</el-button>
                <el-button size="small" type="danger" plain @click="handleDecline(row)">拒绝</el-button>
              </template>
              <template v-else>
                <el-button size="small" type="danger" plain :disabled="row.username === authStore.username" @click="handleRemove(row)">移除</el-button>
              </template>
            </template>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamApi, type TeamProject, type TeamMember } from '@/api/team'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import UserPicker from '@/components/team/UserPicker.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'

/**
 * 团队项目（v7.0 体验补全）：
 * - 「进入」= 切到这个团队项目（全站共享的当前项目），再去 Issues/小队/文档就是在它下面操作
 * - 加成员用姓名搜索选择器，不再手输用户 id
 * - 页头写清楚团队项目与分析项目的区别和第一次用的三步
 */
const router = useRouter()
const authStore = useAuthStore()
const teamStore = useTeamStore()
const isAdmin = computed(() => authStore.isAdmin)

const projects = ref<TeamProject[]>([])
const loading = ref(false)

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ name: '', visibility: 'PRIVATE' as 'PRIVATE' | 'TEAM' })

const membersVisible = ref(false)
const membersLoading = ref(false)
const currentProject = ref<TeamProject | null>(null)
const members = ref<TeamMember[]>([])
const addUserId = ref<string | null>(null)
const addRole = ref<'LEAD' | 'MEMBER'>('MEMBER')
const adding = ref(false)

/** 项目 id → 我的成员身份（null = 非成员，可申请）。 */
const myMembershipMap = ref<Record<string, TeamMember | null>>({})

useCreateHandoff('/admin/projects', openCreate, { allowed: () => isAdmin.value })

async function loadProjects() {
  loading.value = true
  try {
    // 「我的身份」一次查回：以前是每个项目查一次，项目一多几十个并发请求把浏览器连接占满，个别超时后那一行身份就是空的
    const [list, mine] = await Promise.all([
      teamApi.listProjects(),
      teamApi.listMyMemberships().catch(() => [] as TeamMember[]),
    ])
    projects.value = list
    const byProject = new Map(mine.map(m => [m.projectId, m]))
    const map: Record<string, TeamMember | null> = {}
    for (const p of list) map[p.id] = byProject.get(p.id) ?? null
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
    const created = await teamApi.createProject({ name: createForm.name.trim(), visibility: createForm.visibility })
    createVisible.value = false
    await loadProjects()
    await teamStore.refresh()
    ElMessage.success(`项目「${created.name}」已创建，你是项目负责人。下一步：成员管理 → 加同事`)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    creating.value = false
  }
}

function isMemberOf(project: TeamProject) {
  return !!myMembershipMap.value[project.id]
}

function myRoleLabel(project: TeamProject) {
  const m = myMembershipMap.value[project.id]
  // 管理员不用「加入」也能管任何项目：写成「未加入」会让人以为他没权限
  if (!m) return isAdmin.value ? '管理员' : '未加入'
  if (m.status === 'PENDING') return '待审批'
  return m.role === 'LEAD' ? '负责人' : '成员'
}

function myRoleTag(project: TeamProject): 'warning' | 'info' | 'success' {
  const m = myMembershipMap.value[project.id]
  if (!m) return 'info'
  if (m.status === 'PENDING') return 'warning'
  return m.role === 'LEAD' ? 'warning' : 'success'
}

/** 进入 = 切到这个团队项目；登录成员直接去 Issues，非成员停在成员管理旁申请 */
function enter(project: TeamProject) {
  teamStore.setCurrent(project.id)
  router.push('/team/issues')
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
    myMembershipMap.value = { ...myMembershipMap.value, [project.id]: { id: 0, projectId: project.id, userId: 0, username: authStore.username ?? '', role: 'MEMBER', status: 'PENDING', createdAt: 0 } }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '申请失败')
  }
}

/** 当前打开的项目我能不能管成员：管理员或该项目负责人（与后端同口径） */
const canManageCurrent = computed(() => {
  if (!currentProject.value) return false
  if (isAdmin.value) return true
  const m = myMembershipMap.value[currentProject.value.id]
  return m?.status === 'APPROVED' && m.role === 'LEAD'
})

async function openMembers(project: TeamProject) {
  currentProject.value = project
  membersVisible.value = true
  membersLoading.value = true
  try {
    members.value = await teamApi.listMembers(project.id)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载成员列表失败')
  } finally {
    membersLoading.value = false
  }
}

function clearMemberPicker() {
  addUserId.value = null
  addRole.value = 'MEMBER'
}

async function refreshMembers() {
  if (!currentProject.value) return
  members.value = await teamApi.listMembers(currentProject.value.id).catch(() => [])
  const me = await teamApi.myMembership(currentProject.value.id).catch(() => null)
  myMembershipMap.value = { ...myMembershipMap.value, [currentProject.value.id]: me }
  if (currentProject.value.id === teamStore.currentId) teamStore.fetchMembership()
}

async function handleAddMember() {
  if (!addUserId.value || !currentProject.value) {
    ElMessage.warning('请先选择要加的成员')
    return
  }
  adding.value = true
  try {
    await teamApi.addMember(currentProject.value.id, Number(addUserId.value), addRole.value)
    ElMessage.success('已任命')
    addUserId.value = null
    await refreshMembers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '任命失败')
  } finally {
    adding.value = false
  }
}

async function handleApprove(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.addMember(currentProject.value.id, Number(member.userId), 'MEMBER')
    ElMessage.success(`已批准 ${member.username}`)
    await refreshMembers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '批准失败')
  }
}

async function handleDecline(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.removeMember(currentProject.value.id, Number(member.userId))
    ElMessage.success(`已拒绝 ${member.username} 的申请`)
    await refreshMembers()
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
    await teamApi.removeMember(currentProject.value.id, Number(member.userId))
    ElMessage.success('已移除')
    await refreshMembers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '移除失败')
  }
}

onMounted(loadProjects)
</script>

<style scoped>
.mb {
  margin-bottom: 16px;
}

/* 提示里的「下一步」文字和按钮：窄的时候自动换行，按钮不再挤在句尾 */
.alert-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}

.proj-name {
  display: flex;
  align-items: center;
  gap: 8px;
}

.proj-id {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.member-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.member-add {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.member-picker {
  flex: 1;
}

.muted {
  margin: 0 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
