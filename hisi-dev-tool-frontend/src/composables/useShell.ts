import { ref, watch } from 'vue'

/**
 * 外壳共享状态：导航轨手动收起（≤1024px 时 CSS 自动收成图标轨）。
 * 模块级单例，AppHeader 的菜单按钮与 AppSidebar 共用；持久化到 localStorage。
 */
const KEY = 'hisi-rail-collapsed'
const railCollapsed = ref(localStorage.getItem(KEY) === '1')

watch(railCollapsed, (v) => {
  try {
    localStorage.setItem(KEY, v ? '1' : '0')
  } catch { /* ignore */ }
})

export function useShell() {
  return { railCollapsed }
}
