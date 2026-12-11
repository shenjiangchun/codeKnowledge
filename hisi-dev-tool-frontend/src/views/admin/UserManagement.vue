<template>
  <div class="user-management">
    <TeamPageHeader title="成员账号"
      description="在这里给同事建账号：可以设初始密码，也可以留空生成一次性邀请链接（7 天内有效，对方打开后自己设密码）。建完账号，再到「团队项目 → 成员管理」把人加进项目。">
      <el-button type="primary" @click="openCreateDialog">新建用户</el-button>
    </TeamPageHeader>

    <el-table :data="users" v-loading="loading" border stripe>
      <el-table-column prop="id" label="ID" width="80" />
      <el-table-column prop="username" label="用户名" width="200" />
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
      <el-table-column label="操作" min-width="220">
        <template #default="{ row }">
          <template v-if="row.username !== 'root'">
            <el-button size="small" @click="handleToggleStatus(row)" :type="row.status === 'DISABLED' ? 'success' : 'warning'">
              {{ row.status === 'DISABLED' ? '启用' : '禁用' }}
            </el-button>
            <el-button size="small" @click="openResetDialog(row)">重置密码</el-button>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="创建时间">
        <template #default="{ row }">
          {{ formatTime(row.createdAt) }}
        </template>
      </el-table-column>
    </el-table>

    <!-- 新建用户（邀请制）：带初始密码可直接登录；不带则生成一次性邀请链接 -->
    <el-dialog v-model="createVisible" title="新建用户" width="520px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="用户名">
          <el-input v-model="createForm.username" placeholder="2-32位字符" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.role" style="width: 100%">
            <el-option label="管理员" value="ADMIN" />
            <el-option label="成员" value="MEMBER" />
          </el-select>
        </el-form-item>
        <el-form-item label="绑定项目（可选；绑定后激活时成员身份同时生效）">
          <el-select v-model="createForm.projectId" style="width: 100%" clearable filterable placeholder="不绑定">
            <el-option v-for="p in projects" :key="p.id" :label="`${p.name} (${p.id})`" :value="p.id" />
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

    <!-- 创建结果：邀请模式展示一次性链接 -->
    <el-dialog v-model="inviteVisible" title="邀请链接" width="520px" :close-on-click-modal="false">
      <p>已为 <b>{{ inviteResult?.username }}</b> 生成一次性邀请（7 天内有效，激活即失效）：</p>
      <el-input :model-value="inviteUrl" readonly>
        <template #append>
          <el-button @click="copyInviteUrl">复制</el-button>
        </template>
      </el-input>
      <p class="muted">被邀者打开链接设置密码后即可登录。链接仅本次展示，请立即发送。</p>
    </el-dialog>

    <!-- 重置密码 -->
    <el-dialog v-model="resetVisible" :title="`重置密码 — ${resetTarget?.username ?? ''}`" width="420px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="新密码">
          <el-input v-model="resetPassword" type="password" show-password placeholder="至少4位" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetVisible = false">取消</el-button>
        <el-button type="primary" :loading="resetting" @click="handleReset">确认重置</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { userApi, type CreateUserResult } from '@/api/user'
import { teamApi, type TeamProject } from '@/api/team'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import type { UserInfo } from '@/types/api'

// 命令面板 / 首页的「邀请成员」：落到本页即弹出建号对话框
useCreateHandoff('/admin/users', openCreateDialog)

const users = ref<UserInfo[]>([])
const loading = ref(false)

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ username: '', role: 'MEMBER', password: '', projectId: '' })

const inviteVisible = ref(false)
const inviteResult = ref<CreateUserResult | null>(null)
const inviteUrl = ref('')

const resetVisible = ref(false)
const resetting = ref(false)
const resetTarget = ref<UserInfo | null>(null)
const resetPassword = ref('')

const projects = ref<TeamProject[]>([])

async function loadUsers() {
  loading.value = true
  try {
    users.value = await userApi.list()
  } catch {
    ElMessage.error('加载用户列表失败')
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
    ElMessage.success(`已将 ${user.username} 角色改为 ${user.role === 'ADMIN' ? '管理员' : '成员'}`)
  } catch {
    ElMessage.error('修改角色失败')
    await loadUsers()
  }
}

function openCreateDialog() {
  createForm.username = ''
  createForm.role = 'MEMBER'
  createForm.password = ''
  createForm.projectId = ''
  createVisible.value = true
}

async function handleCreate() {
  if (!createForm.username) {
    ElMessage.warning('请输入用户名')
    return
  }
  creating.value = true
  try {
    const result = await userApi.create({
      username: createForm.username,
      role: createForm.role,
      password: createForm.password || undefined,
      projectId: createForm.projectId || undefined
    })
    createVisible.value = false
    if (result.mode === 'invite' && result.inviteToken) {
      inviteResult.value = result
      inviteUrl.value = `${window.location.origin}/activate?token=${result.inviteToken}`
      inviteVisible.value = true
    } else {
      ElMessage.success(`已创建用户 ${result.username}，可用初始密码登录`)
    }
    await loadUsers()
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '创建失败'
    ElMessage.error(msg)
  } finally {
    creating.value = false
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
    await ElMessageBox.confirm(`确认${action}用户 ${user.username}？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await userApi.changeStatus(user.id, next)
    ElMessage.success(`已${action} ${user.username}`)
    await loadUsers()
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : `${action}失败`
    ElMessage.error(msg)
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
    await userApi.resetPassword(resetTarget.value.id, resetPassword.value)
    ElMessage.success(`已重置 ${resetTarget.value.username} 的密码`)
    resetVisible.value = false
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '重置失败'
    ElMessage.error(msg)
  } finally {
    resetting.value = false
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
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
