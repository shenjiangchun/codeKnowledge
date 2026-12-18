<template>
  <el-dialog
    :model-value="modelValue"
    @update:model-value="$emit('update:modelValue', $event)"
    width="min(420px, 100vw - 24px)"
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
      <!-- 登录失败的原因写在框里（不会一闪而过），并告诉人忘记密码 / 没收到邀请链接时该找谁 -->
      <el-alert
        v-if="loginError"
        class="login-error"
        type="error"
        :closable="false"
        show-icon
        :title="loginError"
        description="忘记密码或没收到邀请链接？请联系管理员重置密码或重发邀请链接"
        data-testid="login-error"
      />
      <el-divider style="margin: 14px 0">
        <span class="sso-divider">企业统一身份</span>
      </el-divider>
      <el-input v-model="ssoAssertion" placeholder="企业统一登录凭据（由公司统一身份系统签发）" size="small" />
      <el-button size="small" style="width: 100%; margin-top: 8px" :loading="ssoLoading" @click="handleSso">
        用企业统一身份登录
      </el-button>
      <div class="invite-hint">没有账号？请向管理员索取邀请链接。</div>
    </el-form>
  </el-dialog>
</template>

<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'

/**
 * 登录框。宽度用 min(…) 跟着屏幕走：以前写死 400px，390 宽的手机上比屏幕还宽一点。
 * 文案面向使用者：不出现版本号和「回退链路」这类内部说法。
 */
const props = defineProps<{ modelValue: boolean }>()
defineEmits<{ 'update:modelValue': [value: boolean] }>()

const authStore = useAuthStore()
const loading = ref(false)
const ssoLoading = ref(false)
const ssoAssertion = ref('')
/** 上一次登录失败的原因（显示在框里）；关掉对话框或重新打开时清掉 */
const loginError = ref('')

const loginForm = reactive({ username: '', password: '' })

watch(() => props.modelValue, () => {
  loginError.value = ''
})

async function handleSso() {
  if (!ssoAssertion.value.trim()) {
    ElMessage.warning('请粘贴企业统一登录凭据')
    return
  }
  ssoLoading.value = true
  // 15 秒超时：后端如果一直不响应，不能让人对着一个永远转圈的按钮干等（2026-12-16 角色复测：点了没任何反应）
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 15000)
  try {
    const res = await fetch('/api/auth/sso/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ assertion: ssoAssertion.value.trim() }),
      signal: controller.signal,
    }).then(r => r.json())
    if (res.code === 404) {
      ElMessage.info('本平台没有启用企业统一登录，请用用户名和密码登录')
      return
    }
    if (res.code !== 200 || !res.data?.token) {
      throw new Error(res.message ?? '企业统一身份登录失败')
    }
    localStorage.setItem('hisi-token', res.data.token)
    await authStore.init()
    ElMessage.success('企业统一身份登录成功')
    ssoAssertion.value = ''
  } catch (err: unknown) {
    const timedOut = err instanceof DOMException && err.name === 'AbortError'
    const msg = timedOut ? '企业统一登录服务没有响应，请稍后再试或改用用户名密码' : err instanceof Error ? err.message : '企业统一身份登录失败'
    ElMessage.error(msg)
  } finally {
    clearTimeout(timer)
    ssoLoading.value = false
  }
}

async function handleLogin() {
  if (!loginForm.username || !loginForm.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  loginError.value = ''
  try {
    await authStore.login(loginForm.username, loginForm.password)
    ElMessage.success('登录成功')
    loginForm.username = ''
    loginForm.password = ''
  } catch (err: unknown) {
    // 失败的原因留在框里；接口那边的提示条照常由请求层弹出，这里不再重复弹一条
    loginError.value = err instanceof Error && err.message ? err.message : '登录失败'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-error {
  margin-top: 12px;
}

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
