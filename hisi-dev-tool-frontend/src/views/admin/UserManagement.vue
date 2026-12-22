<template>
  <div class="user-management">
    <TeamPageHeader title="成员账号"
      description="在这里给同事建账号：可以设初始密码，也可以留空生成一次性邀请链接（7 天内有效，对方打开后自己设密码）。建完账号，再到「团队项目 → 成员管理」把人加进项目。">
      <el-button type="primary" @click="openCreateDialog">新建用户</el-button>
    </TeamPageHeader>

    <!-- P8 修复（2026-12-22）：账号多了以后只能靠滚动翻找（admin 体验轮，91 个用户），加搜索与角色/状态筛选 -->
    <div class="user-filters">
      <el-input v-model="userQuery" placeholder="搜索用户名 / 姓名" clearable style="width: 220px" data-test="user-search" />
      <el-select v-model="roleFilter" placeholder="全部角色" clearable style="width: 130px">
        <el-option label="管理员" value="ADMIN" />
        <el-option label="成员" value="MEMBER" />
      </el-select>
      <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width: 130px">
        <el-option label="正常" value="ACTIVE" />
        <el-option label="已禁用" value="DISABLED" />
      </el-select>
      <span class="filter-count">共 {{ filteredUsers.length }} / {{ users.length }} 个账号</span>
    </div>

    <el-table :data="filteredUsers" v-loading="loading" border stripe empty-text="还没有成员账号">
      <el-table-column prop="id" label="ID" width="80" />
      <el-table-column prop="username" label="用户名" width="180" />
      <el-table-column label="姓名" min-width="160">
        <template #default="{ row }">
          <span class="name-cell">
            <UserAvatar :name="row.displayName || row.username" :size="22" />
            <span v-if="row.displayName">{{ row.displayName }}</span>
            <span v-else class="muted">未填写</span>
            <el-button size="small" text type="primary" :disabled="row.username === authStore.username" :title="row.username === authStore.username ? '自己的姓名在右上角菜单里改' : '修改姓名'" @click="openRename(row)">改</el-button>
          </span>
        </template>
      </el-table-column>
      <el-table-column label="角色" width="180">
        <template #default="{ row }">
          <el-select
            v-model="row.role"
            size="small"
            style="width: 130px;"
            @change="handleChangeRole(row)"
            :disabled="row.username === 'root'"
          >
            <el-option label="管理员" value="ADMIN" />
            <el-option label="成员" value="MEMBER" />
          </el-select>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" min-width="360">
        <template #default="{ row }">
          <template v-if="row.username !== 'root'">
            <el-button size="small" @click="handleToggleStatus(row)" :type="row.status === 'DISABLED' ? 'success' : 'warning'">
              {{ row.status === 'DISABLED' ? '启用' : '禁用' }}
            </el-button>
            <el-button size="small" @click="openResetDialog(row)">重置密码</el-button>
            <!-- 待激活的账号：可以重发邀请链接；从没激活过的才可以删除（已经在用的请改为禁用） -->
            <el-button v-if="row.status === 'INVITED'" size="small" type="primary" plain data-testid="user-resend-invite" @click="handleResend(row)">重发邀请链接</el-button>
            <el-button v-if="canRemove(row)" size="small" type="danger" plain data-testid="user-remove" @click="handleRemove(row)">删除</el-button>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="170">
        <template #default="{ row }">
          {{ formatTime(row.createdAt) }}
        </template>
      </el-table-column>
    </el-table>

    <!-- 新建用户（邀请制）：带初始密码可直接登录；不带则生成一次性邀请链接 -->
    <el-dialog v-model="createVisible" title="新建用户" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="用户名（登录用的账号名，@ 提及和指派都认它）">
          <el-input v-model="createForm.username" placeholder="2-32位字符" />
        </el-form-item>
        <el-form-item label="姓名（给大家看的，可以之后再填）">
          <el-input v-model="createForm.displayName" :maxlength="DISPLAY_NAME_MAX" show-word-limit placeholder="如：赵雷" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.role" style="width: 100%">
            <el-option label="管理员" value="ADMIN" />
            <el-option label="成员" value="MEMBER" />
          </el-select>
        </el-form-item>
        <el-form-item label="绑定项目（可选；绑定后激活时成员身份同时生效）">
          <el-select v-model="createForm.projectId" style="width: 100%" clearable filterable placeholder="不绑定" empty-text="还没有团队项目">
            <el-option v-for="p in projects" :key="p.id" :label="p.name" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="初始密码（可选；留空则走邀请链接激活）">
          <el-input v-model="createForm.password" type="password" show-password placeholder="留空 = 生成邀请链接" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 创建 / 重发：邀请模式展示一次性链接 -->
    <el-dialog v-model="inviteVisible" :title="inviteTitle" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <p>已为 <b>{{ personLabel(inviteResult) }}</b> 生成一次性邀请（7 天内有效，激活即失效{{ inviteResent ? '；之前发出去的旧链接已作废' : '' }}）：</p>
      <el-input :model-value="inviteUrl" readonly>
        <template #append>
          <el-button @click="copyInviteUrl">复制</el-button>
        </template>
      </el-input>
      <p class="muted">被邀者打开链接设置密码（可以顺手填姓名）后即可登录。链接仅本次展示，请立即发送。</p>
      <template #footer>
        <el-button type="primary" @click="inviteVisible = false">我已复制，关闭</el-button>
      </template>
    </el-dialog>

    <!-- 重置密码 -->
    <el-dialog v-model="resetVisible" :title="`重置密码 — ${resetTarget ? personLabel(resetTarget) : ''}`" width="min(420px, 100vw - 32px)" :close-on-click-modal="false">
      <el-alert v-if="resetTarget && resetTarget.status === 'INVITED'" type="warning" :closable="false" show-icon class="mb"
        title="这是一个待激活的账号：重置密码会直接把它激活，对方用新密码就能登录，原来的邀请链接作废。" />
      <el-form label-position="top" @submit.prevent="handleReset">
        <el-form-item label="新密码">
          <el-input v-model="resetPassword" type="password" show-password placeholder="至少4位" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetVisible = false">取消</el-button>
        <el-button type="primary" :loading="resetting" @click="handleReset">确认重置</el-button>
      </template>
    </el-dialog>

    <!-- 修改姓名 -->
    <el-dialog v-model="renameVisible" :title="`修改姓名 — ${renameTarget?.username ?? ''}`" width="min(420px, 100vw - 32px)" :close-on-click-modal="false">
      <el-form label-position="top" @submit.prevent="handleRename">
        <el-form-item label="姓名">
          <el-input v-model="renameValue" :maxlength="DISPLAY_NAME_MAX" show-word-limit :placeholder="renameTarget?.username ?? ''" />
        </el-form-item>
      </el-form>
      <p class="muted">只改显示出来的名字；用户名不变，指派、@ 提及仍然认用户名。留空保存 = 清除姓名。</p>
      <template #footer>
        <el-button @click="renameVisible = false">取消</el-button>
        <el-button type="primary" :loading="renaming" @click="handleRename">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { userApi, type CreateUserResult, DISPLAY_NAME_MAX } from '@/api/user'
import { teamApi, type TeamProject } from '@/api/team'
import { notifyApiError } from '@/api/apiError'
import { useAuthStore } from '@/stores/auth'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'
import type { UserInfo } from '@/types/api'

/**
 * 成员账号（管理员）：
 * - 建号可以带姓名；列表有姓名列，能改任何人的姓名（用户名列仍然显示用户名）
 * - 待激活的账号可以「重发邀请链接」；重置密码用在待激活账号上会说清楚「已直接激活」
 * - 「删除」只对从没激活过的账号显示；已经在用的后端会拒绝，提示改为禁用
 */
const authStore = useAuthStore()

// 命令面板 / 首页的「邀请成员」：落到本页即弹出建号对话框
useCreateHandoff('/admin/users', openCreateDialog)

const users = ref<UserInfo[]>([])
const loading = ref(false)

// P8 修复（2026-12-22）：用户名/姓名搜索 + 角色/状态筛选（admin 体验轮：91 个账号靠滚动翻找）
const userQuery = ref('')
const roleFilter = ref('')
const statusFilter = ref('')
const filteredUsers = computed(() => {
  const q = userQuery.value.trim().toLowerCase()
  return users.value.filter(u => {
    if (roleFilter.value && u.role !== roleFilter.value) return false
    if (statusFilter.value && u.status !== statusFilter.value) return false
    if (!q) return true
    return u.username.toLowerCase().includes(q) || (u.displayName ?? '').toLowerCase().includes(q)
  })
})

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ username: '', displayName: '', role: 'MEMBER', password: '', projectId: '' })

const inviteVisible = ref(false)
const inviteTitle = ref('邀请链接')
const inviteResult = ref<CreateUserResult | null>(null)
const inviteResent = ref(false)
const inviteUrl = ref('')

const resetVisible = ref(false)
const resetting = ref(false)
const resetTarget = ref<UserInfo | null>(null)
const resetPassword = ref('')

const renameVisible = ref(false)
const renaming = ref(false)
const renameTarget = ref<UserInfo | null>(null)
const renameValue = ref('')

const projects = ref<TeamProject[]>([])

/** 给人看的称呼：有姓名用姓名，没有用用户名 */
function personLabel(u: { username: string; displayName?: string | null } | null): string {
  if (!u) return ''
  return u.displayName?.trim() || u.username
}

async function loadUsers() {
  loading.value = true
  try {
    users.value = await userApi.list()
  } catch (err: unknown) {
    notifyApiError(err, '加载用户列表失败')
  } finally {
    loading.value = false
  }
}

async function loadProjects() {
  try {
    projects.value = await teamApi.listProjects()
  } catch {
    /* 项目加载失败不阻塞建号 */
  }
}

async function handleChangeRole(user: UserInfo) {
  try {
    await userApi.changeRole(user.id, user.role)
    ElMessage.success(`已将 ${personLabel(user)} 的角色改为 ${user.role === 'ADMIN' ? '管理员' : '成员'}`)
  } catch (err: unknown) {
    notifyApiError(err, '修改角色失败')
    await loadUsers()
  }
}

function openCreateDialog() {
  createForm.username = ''
  createForm.displayName = ''
  createForm.role = 'MEMBER'
  createForm.password = ''
  createForm.projectId = ''
  createVisible.value = true
}

/** 邀请链接（建号邀请模式、重发邀请共用）：结果和建号一样要展示一次性链接 */
function showInvite(result: CreateUserResult, resent: boolean) {
  inviteResult.value = result
  inviteResent.value = resent
  inviteTitle.value = resent ? '重发的邀请链接' : '邀请链接'
  inviteUrl.value = `${window.location.origin}/activate?token=${result.inviteToken ?? ''}`
  inviteVisible.value = true
}

async function handleCreate() {
  if (!createForm.username.trim()) {
    ElMessage.warning('请输入用户名')
    return
  }
  creating.value = true
  try {
    const displayName = createForm.displayName.trim()
    const result = await userApi.create({
      username: createForm.username.trim(),
      displayName: displayName || undefined,
      role: createForm.role,
      password: createForm.password || undefined,
      projectId: createForm.projectId || undefined
    })
    createVisible.value = false
    if (result.mode === 'invite' && result.inviteToken) {
      showInvite(result, false)
    } else {
      ElMessage.success(`已创建用户 ${personLabel(result)}，可用初始密码登录`)
    }
    await loadUsers()
  } catch (err: unknown) {
    notifyApiError(err, '创建失败')
  } finally {
    creating.value = false
  }
}

/** 重发邀请链接：只有待激活的账号可以，后端对其余账号返回 409 */
async function handleResend(user: UserInfo) {
  try {
    await ElMessageBox.confirm(`给 ${personLabel(user)} 重新生成邀请链接？之前发出去的旧链接会作废。`, '重发邀请链接', { type: 'info' })
  } catch {
    return
  }
  try {
    const result = await userApi.resendInvite(user.id)
    if (result.inviteToken) showInvite(result, true)
    else ElMessage.warning('后端没有返回邀请链接，请稍后再试')
    await loadUsers()
  } catch (err: unknown) {
    notifyApiError(err, '重发失败')
  }
}

/** 删除只对从没激活过的账号开放（已经在用的请改为禁用）；自己的账号不能删 */
function canRemove(user: UserInfo): boolean {
  return user.status === 'INVITED' && user.username !== authStore.username && user.username !== 'root'
}

async function handleRemove(user: UserInfo) {
  try {
    await ElMessageBox.confirm(`删除账号 ${personLabel(user)}？它从没激活过，删除后不可恢复。邀请发错人时用这个。`, '删除账号', { type: 'warning' })
  } catch {
    return
  }
  try {
    await userApi.remove(user.id)
    ElMessage.success(`已删除 ${personLabel(user)}`)
    await loadUsers()
  } catch (err: unknown) {
    // 已经在用的账号后端会拒绝（409）：按它的话提示改为禁用
    notifyApiError(err, '删除失败')
  }
}

async function copyInviteUrl() {
  try {
    await navigator.clipboard.writeText(inviteUrl.value)
    ElMessage.success('邀请链接已复制')
  } catch {
    ElMessage.warning('复制失败，请手动复制')
  }
}

async function handleToggleStatus(user: UserInfo) {
  const next = user.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED'
  const action = next === 'DISABLED' ? '禁用' : '启用'
  try {
    await ElMessageBox.confirm(`确认${action}用户 ${personLabel(user)}？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await userApi.changeStatus(user.id, next)
    ElMessage.success(`已${action} ${personLabel(user)}`)
    await loadUsers()
  } catch (err: unknown) {
    notifyApiError(err, `${action}失败`)
  }
}

function openResetDialog(user: UserInfo) {
  resetTarget.value = user
  resetPassword.value = ''
  resetVisible.value = true
}

async function handleReset() {
  if (!resetTarget.value || resetPassword.value.length < 4) {
    ElMessage.warning('密码至少4位')
    return
  }
  resetting.value = true
  try {
    const result = await userApi.resetPassword(resetTarget.value.id, resetPassword.value)
    // 待激活的账号会被直接激活：按后端返回的 activated / message 说清楚
    const fallback = result?.activated
      ? '密码已设置，账号已激活：可以直接用新密码登录，原邀请链接作废'
      : '密码已重置，下次登录请用新密码'
    ElMessage.success(result?.message?.trim() || fallback)
    resetVisible.value = false
    await loadUsers()
  } catch (err: unknown) {
    notifyApiError(err, '重置失败')
  } finally {
    resetting.value = false
  }
}

function openRename(user: UserInfo) {
  renameTarget.value = user
  renameValue.value = user.displayName ?? ''
  renameVisible.value = true
}

async function handleRename() {
  if (!renameTarget.value || renaming.value) return
  const value = renameValue.value.trim()
  if (value.length > DISPLAY_NAME_MAX) {
    ElMessage.warning(`姓名不能超过 ${DISPLAY_NAME_MAX} 个字`)
    return
  }
  renaming.value = true
  try {
    await userApi.rename(renameTarget.value.id, value)
    ElMessage.success(value ? `姓名已改为 ${value}` : '已清除姓名')
    renameVisible.value = false
    await loadUsers()
  } catch (err: unknown) {
    notifyApiError(err, '保存失败')
  } finally {
    renaming.value = false
  }
}

function statusLabel(status: string) {
  return { ACTIVE: '正常', DISABLED: '已禁用', INVITED: '待激活' }[status] ?? status
}

function statusTagType(status: string): 'success' | 'danger' | 'warning' | 'info' {
  const map: Record<string, 'success' | 'danger' | 'warning' | 'info'> = {
    ACTIVE: 'success', DISABLED: 'danger', INVITED: 'warning'
  }
  return map[status] ?? 'info'
}

function formatTime(ts: number) {
  if (!ts) return '-'
  return new Date(ts * 1000).toLocaleString()
}

onMounted(() => {
  loadUsers()
  loadProjects()
})
</script>

<style scoped>
/* P8：搜索/筛选条 */
.user-filters {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.filter-count {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.mb {
  margin-bottom: 12px;
}

.name-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
</style>
