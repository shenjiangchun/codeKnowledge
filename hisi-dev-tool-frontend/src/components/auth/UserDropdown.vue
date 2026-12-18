<template>
  <div class="user-dropdown">
    <!-- 已登录 -->
    <template v-if="authStore.isLoggedIn">
      <el-dropdown trigger="click">
        <!-- 显示姓名；没填姓名时显示用户名。悬停能看到用户名（找人的时候用的是它） -->
        <span class="user-info" :title="`@${authStore.username}`" data-testid="user-name">
          <span class="username">{{ authStore.displayNameOrUsername }}</span>
          <el-tag :type="authStore.isAdmin ? 'danger' : 'info'" size="small" class="role-tag">
            {{ authStore.isAdmin ? '管理员' : '成员' }}
          </el-tag>
        </span>
        <template #dropdown>
          <el-dropdown-menu>
            <!-- 抬头：我是谁。「个人」相关的事（姓名、退出登录）都放在最上面，不用往下找 -->
            <el-dropdown-item disabled class="user-head" data-testid="user-head">
              <span class="head-name">{{ authStore.displayNameOrUsername }}</span>
              <span v-if="authStore.displayNameOrUsername !== authStore.username" class="head-handle">@{{ authStore.username }}</span>
            </el-dropdown-item>
            <el-dropdown-item data-testid="menu-rename" @click="renameSelf">
              <el-icon><EditPen /></el-icon>
              修改我的姓名
            </el-dropdown-item>
            <el-dropdown-item data-testid="menu-logout" @click="handleLogout">
              <el-icon><SwitchButton /></el-icon>
              退出登录
            </el-dropdown-item>
            <el-dropdown-item v-if="authStore.isAdmin" divided data-testid="menu-users" @click="goUserManagement">
              <el-icon><User /></el-icon>
              成员账号
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </template>
    <!-- 未登录 -->
    <template v-else>
      <el-button type="primary" size="small" plain data-testid="login-button" @click="authStore.showLoginDialog = true">
        登录
      </el-button>
    </template>
    <LoginDialog v-model="authStore.showLoginDialog" />
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import { EditPen, User, SwitchButton } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { renameDoneMessage, validateDisplayNameInput } from './displayName'
import LoginDialog from './LoginDialog.vue'

const authStore = useAuthStore()
const router = useRouter()

function goUserManagement() {
  router.push('/admin/users')
}

/** 修改自己的姓名：弹出输入框，确认后保存 */
async function renameSelf() {
  let input: string
  try {
    const result = await ElMessageBox.prompt(
      '姓名是给大家看的称呼，最多 32 个字。留空并保存表示不显示姓名，改用用户名。',
      '修改我的姓名',
      {
        confirmButtonText: '保存',
        cancelButtonText: '取消',
        inputValue: authStore.displayName ?? '',
        inputPlaceholder: '如：赵雷',
        inputValidator: validateDisplayNameInput,
      },
    )
    input = result.value
  } catch {
    // 点了「取消」或直接关掉：什么都不做
    return
  }
  try {
    const saved = await authStore.renameSelf(input)
    ElMessage.success(renameDoneMessage(saved, authStore.username))
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '姓名没有保存成功，请稍后再试')
  }
}

/** 退出登录前先确认（试用者反映过「退出登录没有确认」） */
async function handleLogout() {
  try {
    await ElMessageBox.confirm(
      '退出后要重新登录才能继续使用。确定退出登录吗？',
      '退出登录',
      { confirmButtonText: '退出登录', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    // 点了「取消」或直接关掉：不退出
    return
  }
  authStore.logout()
}
</script>

<style scoped>
.user-dropdown {
  display: flex;
  align-items: center;
}

.user-info {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  color: var(--color-text-primary);
}

.username {
  font-size: 14px;
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-tag {
  border: none;
}

/* 菜单抬头：不可点，只是「我是谁」 */
.user-head {
  cursor: default;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding-top: 10px;
  padding-bottom: 10px;
}

.head-name {
  font-weight: 600;
  color: var(--color-text-primary);
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.head-handle {
  font-size: 12px;
  color: var(--color-text-muted);
}
</style>
