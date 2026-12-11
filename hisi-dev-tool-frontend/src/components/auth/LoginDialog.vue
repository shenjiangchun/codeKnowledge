<template>
  <el-dialog
    :model-value="modelValue"
    @update:model-value="$emit('update:modelValue', $event)"
    width="400px"
    :close-on-click-modal="false"
    title="登录"
  >
    <el-form @submit.prevent="handleLogin" label-position="top">
      <el-form-item label="用户名">
        <el-input v-model="loginForm.username" placeholder="请输入用户名" />
      </el-form-item>
      <el-form-item label="密码">
        <el-input v-model="loginForm.password" type="password" show-password placeholder="请输入密码" />
      </el-form-item>
      <el-button type="primary" :loading="loading" native-type="submit" style="width: 100%">
        登录
      </el-button>
      <el-divider style="margin: 14px 0">
        <span class="sso-divider">企业统一身份</span>
      </el-divider>
      <el-input v-model="ssoAssertion" placeholder="SSO 断言（企业 IdP 签发）" size="small" />
      <el-button size="small" style="width: 100%; margin-top: 8px" :loading="ssoLoading" @click="handleSso">
        SSO 登录（未配置时自动回退邀请登录）
      </el-button>
      <div class="invite-hint">没有账号？请向管理员索取邀请链接（v7.0 起不再开放注册）。</div>
    </el-form>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, reactive } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'

defineProps<{ modelValue: boolean }>()
defineEmits<{ 'update:modelValue': [value: boolean] }>()

const authStore = useAuthStore()
const loading = ref(false)
const ssoLoading = ref(false)
const ssoAssertion = ref('')

const loginForm = reactive({ username: '', password: '' })

async function handleSso() {
  if (!ssoAssertion.value.trim()) {
    ElMessage.warning('请输入 SSO 断言')
    return
  }
  ssoLoading.value = true
  try {
    const res = await fetch('/api/auth/sso/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ assertion: ssoAssertion.value.trim() }),
    }).then(r => r.json())
    if (res.code === 404) {
      ElMessage.info('SSO 未配置，请使用邀请登录（回退链路正常）')
      return
    }
    if (res.code !== 200 || !res.data?.token) {
      throw new Error(res.message ?? 'SSO 登录失败')
    }
    localStorage.setItem('hisi-token', res.data.token)
    await authStore.init()
    ElMessage.success('SSO 登录成功')
    ssoAssertion.value = ''
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : 'SSO 登录失败'
    ElMessage.error(msg)
  } finally {
    ssoLoading.value = false
  }
}

async function handleLogin() {
  if (!loginForm.username || !loginForm.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    await authStore.login(loginForm.username, loginForm.password)
    ElMessage.success('登录成功')
    loginForm.username = ''
    loginForm.password = ''
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '登录失败'
    ElMessage.error(msg)
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.invite-hint {
  margin-top: 12px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  text-align: center;
}
.sso-divider {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
