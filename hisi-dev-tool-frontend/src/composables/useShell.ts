import { onActivated, onDeactivated, onMounted, ref, watch, type Ref } from 'vue'

/**
 * 外壳共享状态：导航轨手动收起（≤1024px 时自动收成图标轨）。
 * 模块级单例，AppHeader 的菜单按钮与 AppSidebar 共用；持久化到 localStorage。
 */
const KEY = 'hisi-rail-collapsed'
const NAV_KEY = 'hisi-nav-open'
export const railCollapsed = ref(localStorage.getItem(KEY) === '1')

watch(railCollapsed, (v) => {
  try {
    localStorage.setItem(KEY, v ? '1' : '0')
  } catch { /* ignore */ }
})

/** 窗口宽度 ≤1024px：CSS 媒体查询收成图标轨，模板据此改渲染两级导航（AppSidebar 负责监听） */
export const railNarrow = ref(typeof window !== 'undefined'
  && window.matchMedia('(max-width: 1024px)').matches)

/** 顶栏「在看项目」抽屉的开关：侧栏里置灰的分析项被点击时也能打开它，不再毫无反应 */
export const projectOpen = ref(false)

/** 命令面板（Ctrl+K）的开关：首页等处也能直接拉起搜索 */
export const paletteOpen = ref(false)

/**
 * 「落地即新建」的跨页请求：命令面板/首页把目标页路径放在这里再跳转，
 * 目标页挂载或回到前台时取走并打开新建对话框（不走 ?new= 查询参数——
 * 页面按 fullPath 缓存，带参数会多存一份实例）。
 * 值是目标页的路径；用户改去了别的页面时由 AppLayout 清掉，避免日后误弹。
 */
export const pendingCreate = ref<string | null>(null)

/**
 * 侧栏展开的分组（两级导航）。默认只展开当前路由所在分组；
 * 用户手动展开/收起的记在这里，刷新后保持。
 */
function loadNavOpen(): Set<string> {
  try {
    const raw = localStorage.getItem(NAV_KEY)
    if (raw) {
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed)) return new Set(parsed.map(String))
    }
  } catch { /* ignore */ }
  return new Set()
}
export const navOpen = ref<Set<string>>(loadNavOpen())

watch(navOpen, (v) => {
  try {
    localStorage.setItem(NAV_KEY, JSON.stringify([...v]))
  } catch { /* ignore */ }
}, { deep: true })

export function toggleNavGroup(key: string, open?: boolean) {
  const next = new Set(navOpen.value)
  const target = open ?? !next.has(key)
  if (target) next.add(key)
  else next.delete(key)
  navOpen.value = next
}

export function useShell() {
  return {
    railCollapsed, railNarrow, projectOpen, paletteOpen, pendingCreate, navOpen, toggleNavGroup,
  }
}

/**
 * 页面侧消费「落地即新建」请求：挂载或从缓存回到前台时，若是冲本页来的就打开新建对话框。
 * - when：就绪条件（如团队项目清单加载完）。没就绪时请求先留着，就绪后再取。
 * - allowed：当前用户能不能建；不能时请求同样被取走（不残留），并调 denied 说明原因。
 *
 * 人已经在本页时也要管用（Ctrl+K →「新建 Issue」时人就在 Issues 页）：这时路由不变，
 * 不会有挂载 / 回到前台事件，所以同时盯着请求本身——它一出现、而本页在前台，就接住。
 */
export function useCreateHandoff(
  path: string,
  open: () => void,
  opts: { when?: Ref<boolean>; allowed?: () => boolean; denied?: () => void } = {},
) {
  const { pendingCreate } = useShell()
  // 被 keep-alive 缓存时在后台：后台的页面不接请求（等它回到前台再接）
  let active = true

  const tryConsume = () => {
    if (pendingCreate.value !== path) return
    if (opts.when && !opts.when.value) return
    pendingCreate.value = null
    if (!opts.allowed || opts.allowed()) {
      open()
    } else {
      opts.denied?.()
    }
  }
  onMounted(() => {
    active = true
    tryConsume()
  })
  watch(pendingCreate, () => {
    if (active) tryConsume()
  })
  onActivated(() => {
    active = true
    tryConsume()
  })
  onDeactivated(() => {
    active = false
  })
  if (opts.when) watch(opts.when, () => {
    if (active) tryConsume()
  })
}
