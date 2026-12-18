<template>
  <div class="activate-page">
    <el-card class="activate-card" shadow="always">
      <template #header>
        <h2 style="margin: 0">接受邀请</h2>
      </template>

      <div v-if="state === 'loading'" class="center">正在核验邀请…</div>

      <div v-else-if="state === 'invalid'" class="center">
        <el-result icon="error" title="邀请无效" sub-title="邀请不存在、已过期或已激活，请联系管理员重新邀请">
          <template #extra>
            <el-button type="primary" @click="goHome">返回首页</el-button>
          </template>
        </el-result>
      </div>

      <el-form v-else label-position="top" @submit.prevent="handleActivate">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          :title="`正在为「${inviteInfo?.username}」设置登录密码`"
          style="margin-bottom: 16px"
        />
        <el-form-item label="姓名（给大家看的，可以之后再改）">
          <el-input v-model="displayName" :maxlength="32" show-word-limit placeholder="如：赵雷" />
        </el-form-item>
        <el-form-item label="设置密码">
          <el-input v-model="password" type="password" show-password placeholder="至少4位" />
        </el-form-item>
        <el-form-item label="确认密码">
          <el-input v-model="confirm" type="password" show-password placeholder="再次输入" />
        </el-form-item>
        <el-button type="primary" :loading="submitting" native-type="submit" style="width: 100%">
          激活并登录
        </el-button>
      </el-form>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { authApi } from '@/api/auth'
import { useAuthStore } from '@/stores/auth'

type State = 'loading' | 'ready' | 'invalid'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()

const state = ref<State>('loading')
const inviteInfo = ref<{ username: string; role: string; projectId: string } | null>(null)
/** 姓名（2026-12-15）：激活时可以顺手填，之后在右上角菜单里也能改 */
const displayName = ref('')
const password = ref('')
const confirm = ref('')
const submitting = ref(false)

const token = typeof route.query.token === 'string' ? route.query.token : ''

onMounted(async () => {
  if (!token) {
    state.value = 'invalid'
    return
  }
  try {
    inviteInfo.value = await authApi.inviteInfo(token)
    state.value = 'ready'
  } catch {
    state.value = 'invalid'
  }
})

async function handleActivate() {
  if (password.value.length < 4) {
    ElMessage.warning('密码至少4位')
    return
  }
  if (password.value !== confirm.value) {
    ElMessage.warning('两次输入的密码不一致')
    return
  }
  submitting.value = true
  try {
    await authStore.activate(token, password.value, displayName.value.trim())
    ElMessage.success('激活成功，已登录')
    router.push('/')
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '激活失败'
    ElMessage.error(msg)
    state.value = 'invalid'
  } finally {
    submitting.value = false
  }
}

function goHome() {
  router.push('/')
}
</script>

<style scoped>
.activate-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--el-bg-color-page, #f5f7fa);
}

.activate-card {
  width: min(440px, 100vw - 24px);
}

.center {
  padding: 16px 0;
}
</style>
