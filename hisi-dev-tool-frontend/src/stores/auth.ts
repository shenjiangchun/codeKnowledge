import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { authApi } from '@/api/auth'
import { userApi } from '@/api/user'

const TOKEN_KEY = 'hisi-token'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(localStorage.getItem(TOKEN_KEY))
  const username = ref<string | null>(null)
  const role = ref<string | null>(null)
  /** 姓名（给人看的）。判断「是不是我」一律比 username；这里只用于显示 */
  const displayName = ref<string | null>(null)
  const showLoginDialog = ref(false)
  const initialized = ref(false)

  const isLoggedIn = computed(() => !!token.value && !!username.value)
  const isAdmin = computed(() => role.value === 'ADMIN')
  /** 界面上称呼一个人：有姓名用姓名，没有用用户名 */
  const displayNameOrUsername = computed(() => (displayName.value ?? '').trim() || username.value || '')

  async function init() {
    if (!token.value) {
      initialized.value = true
      return
    }
    try {
      const me = await authApi.me()
      if (me) {
        username.value = me.username
        role.value = me.role
        displayName.value = me.displayName ?? ''
      } else {
        clearAuth()
      }
    } catch {
      clearAuth()
    } finally {
      initialized.value = true
    }
  }

  function setAuth(newToken: string, newUser: string, newRole: string, newName?: string | null) {
    token.value = newToken
    username.value = newUser
    role.value = newRole
    displayName.value = newName ?? ''
    localStorage.setItem(TOKEN_KEY, newToken)
  }

  function clearAuth() {
    token.value = null
    username.value = null
    role.value = null
    displayName.value = null
    localStorage.removeItem(TOKEN_KEY)
  }

  async function login(user: string, password: string) {
    const res = await authApi.login(user, password)
    setAuth(res.token, res.username, res.role, res.displayName)
    showLoginDialog.value = false
  }

  /** 邀请激活：凭一次性令牌设置密码（可以顺手填姓名），成功后自动登录（v7.0 M1 邀请制）。姓名以接口返回的为准。 */
  async function activate(token: string, password: string, name?: string) {
    const trimmed = (name ?? '').trim()
    const res = await authApi.activate(token, password, trimmed || undefined)
    setAuth(res.token, res.username, res.role, res.displayName ?? '')
  }

  /**
   * 改自己的姓名：成功后更新 store（右上角菜单的「修改我的姓名」入口在 layout 里，调这个方法即可）。
   * 返回后端收下的姓名（空串 = 已清空）。
   */
  async function renameSelf(name: string): Promise<string> {
    const next = (name ?? '').trim()
    await userApi.renameSelf(next)
    displayName.value = next
    return next
  }

  function logout() {
    clearAuth()
  }

  return {
    token, username, role, displayName, showLoginDialog, initialized,
    isLoggedIn, isAdmin, displayNameOrUsername,
    init, login, activate, renameSelf, logout
  }
})
