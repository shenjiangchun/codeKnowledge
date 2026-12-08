import { watch, type Directive, type WatchStopHandle } from 'vue'
import type { Pinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'

type WriteEl = HTMLElement & { __writeWatch?: WatchStopHandle }

/**
 * v-write：写操作入口按角色隐藏（team-platform「成员无法写 … 平台页面按角色隐藏相应操作入口」）。
 *
 * 后端 AdminOnlyInterceptor 对非 GET 请求一律要 ADMIN，成员点了带 v-write 的控件只会 403，
 * 所以非管理员不显示这些控件。用 display:none 而不是把节点摘掉：同一个元素上可以照常写 v-if / v-else，
 * 不会因为摘掉一个分支把 else 分支放出来。
 *
 * 只能用在有根元素的元素/组件上（el-table-column、el-dialog 这类无根元素的不行，改用 v-if="authStore.isAdmin"）。
 * 标记同时会给元素加 data-write，E2E 用它核对「管理员全部可见、成员全部不可见」。
 */
export function createWriteDirective(pinia: Pinia): Directive<WriteEl> {
  // 指令钩子里没有组件实例，拿不到注入的 pinia，所以在这里取好 store
  const auth = useAuthStore(pinia)
  return {
    mounted(el) {
      if (typeof el.setAttribute !== 'function') {
        if (import.meta.env.DEV) {
          console.warn('[v-write] 用在了无根元素的组件上，请改用 v-if="authStore.isAdmin"', el)
        }
        return
      }
      el.setAttribute('data-write', '')
      const previous = { value: el.style.getPropertyValue('display'), priority: el.style.getPropertyPriority('display') }
      const apply = () => {
        if (auth.isAdmin) {
          if (previous.value) el.style.setProperty('display', previous.value, previous.priority)
          else el.style.removeProperty('display')
        } else {
          el.style.setProperty('display', 'none', 'important')
        }
      }
      el.__writeWatch = watch(() => auth.isAdmin, apply, { immediate: true })
    },
    unmounted(el) {
      el.__writeWatch?.()
    },
  }
}
