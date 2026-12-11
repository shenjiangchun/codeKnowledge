<script setup lang="ts">
import { computed, onActivated, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowRight } from '@element-plus/icons-vue'
import { HOME_ITEM, NAV_GROUPS, groupKeyOf, isItemActive, type NavGroup, type NavItem } from './nav'
import TeamProjectSwitch from './TeamProjectSwitch.vue'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { inboxApi } from '@/api/inbox'
import { useShell } from '@/composables/useShell'

/**
 * 侧栏（v7.0 体验补全：两级可折叠）。
 * 结构 = 品牌 / 团队项目切换器 / 首页 / 9 个分组（点开才看二级）。
 * 导航模型在 ./nav.ts，与命令面板共用；角色感知：仅管理员的分组/项对成员不渲染。
 * 收起态（手动或 ≤1024px）是图标轨：点分组图标弹出该组的二级。
 */
const props = defineProps<{ mobileOpen?: boolean }>()
const emit = defineEmits<{ (e: 'close'): void }>()

const route = useRoute()
const appStore = useAppStore()
const authStore = useAuthStore()
// 顶层解构:模板里这些 ref 才会被自动解包
const { railCollapsed, railNarrow, projectOpen, navOpen, toggleNavGroup } = useShell()

// 窄屏判定走 JS 而不是纯 CSS：两级导航在图标轨下要换一种渲染（弹出层），模板得知道当前是不是收起态
let media: MediaQueryList | null = null
function onMediaChange(e: MediaQueryListEvent) {
  railNarrow.value = e.matches
}

/** 折叠态 = 手动收起或窄屏；移动端抽屉拉开时始终全宽全标签 */
const collapsed = computed(() => (railCollapsed.value || railNarrow.value) && !props.mobileOpen)

const groups = computed(() => NAV_GROUPS
  .filter(g => !g.adminOnly || authStore.isAdmin)
  .map(g => ({ ...g, items: g.items.filter(i => !i.adminOnly || authStore.isAdmin) })))

function isDisabled(item: NavItem) {
  return !appStore.availableMenus[item.menuKey]
}

function isOpen(group: NavGroup) {
  return navOpen.value.has(group.key)
}

function isActiveGroup(group: NavGroup) {
  return group.items.some(i => isItemActive(i, route.path))
}

// ── 图标轨下的分组弹出层 ──
// 必须声明在下面 immediate 的路由 watch 之前：watch 在 setup 期同步执行回调
const flyout = ref<{ key: string; top: number } | null>(null)
const flyoutGroup = computed(() => groups.value.find(g => g.key === flyout.value?.key) ?? null)
function closeFlyout() {
  flyout.value = null
}
function onFlyoutKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') closeFlyout()
}

// 当前路由所在的分组自动展开（只开不关，用户手动展开的其它分组保持）
watch(() => route.path, (path) => {
  const key = groupKeyOf(path)
  if (key && !navOpen.value.has(key)) toggleNavGroup(key, true)
  closeFlyout()
}, { immediate: true })

function onGroupClick(e: MouseEvent, group: NavGroup) {
  if (collapsed.value) {
    const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
    flyout.value = {
      key: group.key,
      top: Math.max(8, Math.min(Math.round(rect.top), window.innerHeight - 220)),
    }
    return
  }
  toggleNavGroup(group.key)
}

/** 置灰项 = 还没选分析项目：点它打开顶栏「在看项目」抽屉并说明原因，而不是毫无反应 */
function onNavClick(e: MouseEvent, item: NavItem) {
  closeFlyout()
  if (isDisabled(item)) {
    e.preventDefault()
    ElMessage.info('这个页面需要先勾选要分析的代码仓库')
    projectOpen.value = true
    return
  }
  emit('close')
}

// ── 收件箱未读角标 ──
const unread = ref(0)
let unreadTimer: ReturnType<typeof setInterval> | null = null
async function refreshUnread() {
  if (!authStore.isLoggedIn) {
    unread.value = 0
    return
  }
  try {
    const res = await inboxApi.unreadCount()
    unread.value = Number(res?.unread ?? 0) || 0
  } catch {
    /* 后端不可用时静默，下个周期重试 */
  }
}
watch(() => route.fullPath, () => {
  if (authStore.isLoggedIn) refreshUnread()
})

onMounted(() => {
  media = window.matchMedia('(max-width: 1024px)')
  railNarrow.value = media.matches
  media.addEventListener('change', onMediaChange)
  window.addEventListener('keydown', onFlyoutKeydown)
  refreshUnread()
  unreadTimer = setInterval(refreshUnread, 60_000)
})
onActivated(() => {
  if (authStore.isLoggedIn) refreshUnread()
})
onUnmounted(() => {
  media?.removeEventListener('change', onMediaChange)
  window.removeEventListener('keydown', onFlyoutKeydown)
  if (unreadTimer) clearInterval(unreadTimer)
})
</script>

<template>
  <aside class="app-sidebar" :class="{ collapsed, 'mobile-open': mobileOpen }">
    <div class="sidebar-brand">
      <span class="brand-glyph" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 3 4 7.5v9L12 21l8-4.5v-9L12 3Z" />
          <path d="M4 7.5 12 12l8-4.5" />
          <path d="M12 12v9" />
        </svg>
      </span>
      <span class="brand-name">HiSi DevTool</span>
    </div>

    <TeamProjectSwitch v-if="!collapsed" />

    <nav class="sidebar-nav" aria-label="主导航">
      <router-link
        :to="HOME_ITEM.index"
        class="nav-item nav-home"
        :class="{ active: isItemActive(HOME_ITEM, route.path) }"
        :title="collapsed ? HOME_ITEM.title : HOME_ITEM.hint"
        @click="emit('close')"
      >
        <el-icon><component :is="HOME_ITEM.icon" /></el-icon>
        <span class="grow">{{ HOME_ITEM.title }}</span>
      </router-link>

      <template v-for="group in groups" :key="group.key">
        <button
          type="button"
          class="nav-group"
          :class="{ open: isOpen(group), 'has-active': isActiveGroup(group) }"
          :data-group="group.key"
          :aria-expanded="isOpen(group)"
          :title="collapsed ? group.label : undefined"
          @click="onGroupClick($event, group)"
        >
          <el-icon><component :is="group.icon" /></el-icon>
          <span class="grow">{{ group.label }}</span>
          <el-icon class="chev" aria-hidden="true"><ArrowRight /></el-icon>
        </button>

        <template v-if="!collapsed && isOpen(group)">
          <router-link
            v-for="item in group.items"
            :key="item.index"
            :to="item.index"
            class="nav-item nav-sub"
            :class="{ active: isItemActive(item, route.path), disabled: isDisabled(item) }"
            :aria-disabled="isDisabled(item) ? 'true' : undefined"
            :aria-current="isItemActive(item, route.path) ? 'page' : undefined"
            :title="isDisabled(item) ? '需先在顶栏勾选要分析的项目——点击去勾选' : item.hint"
            @click="onNavClick($event, item)"
          >
            <span class="sub-dot" aria-hidden="true"></span>
            <span class="grow">{{ item.title }}</span>
            <span v-if="item.index === '/team/inbox' && unread > 0" class="nav-badge" :title="`${unread} 条未读`">
              {{ unread > 99 ? '99+' : unread }}
            </span>
          </router-link>
        </template>
      </template>
    </nav>
  </aside>

  <!-- 图标轨（收起态）下点分组图标：弹出该组的二级 -->
  <Teleport to="body">
    <template v-if="flyout && flyoutGroup">
      <div class="nav-flyout-backdrop" @click="closeFlyout" @contextmenu.prevent></div>
      <div class="nav-flyout" :style="{ top: flyout.top + 'px' }" role="menu" :aria-label="flyoutGroup.label">
        <div class="nav-flyout-title">{{ flyoutGroup.label }}</div>
        <router-link
          v-for="item in flyoutGroup.items"
          :key="item.index"
          :to="item.index"
          class="nav-item nav-flyout-item"
          :class="{ active: isItemActive(item, route.path), disabled: isDisabled(item) }"
          role="menuitem"
          :title="isDisabled(item) ? '需先在顶栏勾选要分析的项目——点击去勾选' : item.hint"
          @click="onNavClick($event, item)"
        >
          <span class="grow">{{ item.title }}</span>
          <span v-if="item.index === '/team/inbox' && unread > 0" class="nav-badge">
            {{ unread > 99 ? '99+' : unread }}
          </span>
        </router-link>
      </div>
    </template>
  </Teleport>

  <div v-if="mobileOpen" class="sidebar-backdrop" aria-hidden="true" @click="emit('close')" />
</template>

<style scoped>
.app-sidebar {
  width: var(--rail-w);
  background: var(--color-rail);
  border-right: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  overflow: hidden;
  transition: width var(--dur) ease;
}

/* ── 品牌区 ── */
.sidebar-brand {
  height: var(--topbar-h);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 12px 0 16px;
  flex-shrink: 0;
}

.brand-glyph {
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: var(--color-ink);
  color: #fff;
  flex: none;
}

.brand-glyph svg {
  width: 15px;
  height: 15px;
}

.brand-name {
  font-family: var(--font-display);
  font-weight: 600;
  font-size: var(--fs-14);
  letter-spacing: 0.02em;
  white-space: nowrap;
}

/* ── 导航 ── */
.sidebar-nav {
  flex: 1;
  overflow-y: auto;
  padding: 6px 8px 12px;
  scrollbar-width: thin;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  height: 34px;
  padding: 0 10px;
  border-radius: var(--radius-sm);
  font-size: var(--fs-14);
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--color-text-primary);
  cursor: pointer;
  text-decoration: none;
  margin: 1px 0;
  min-width: 0;
  white-space: nowrap;
  transition: background-color var(--dur), color var(--dur);
}

.nav-item:hover:not(.disabled) {
  background: var(--color-surface-2);
}

.nav-item.active {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.nav-item.active :deep(.el-icon) {
  color: var(--color-accent-hover);
}

/* 置灰 = 还没选分析项目：仍可点（点了打开勾选抽屉），只是降透明度并给出提示 */
.nav-item.disabled {
  opacity: 0.45;
}

.nav-item:focus-visible,
.nav-group:focus-visible {
  outline: 2px solid var(--color-accent);
  outline-offset: -2px;
}

.nav-item :deep(.el-icon) {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  color: var(--color-icon);
}

.grow {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 一级分组头 */
.nav-group {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  height: 36px;
  padding: 0 10px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--color-text-primary);
  text-align: left;
  cursor: pointer;
  margin: 1px 0;
  transition: background-color var(--dur), color var(--dur);
}

.nav-group:hover {
  background: var(--color-surface-2);
}

.nav-group.has-active {
  color: var(--color-accent-hover);
}

.nav-group.has-active > :deep(.el-icon) {
  color: var(--color-accent-hover);
}

.nav-group :deep(.el-icon) {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  color: var(--color-icon);
}

.nav-group .chev {
  width: 12px;
  height: 12px;
  transition: transform var(--dur);
}

.nav-group.open .chev {
  transform: rotate(90deg);
}

/* 二级项：缩进 + 圆点 */
.nav-sub {
  height: 32px;
  padding-left: 14px;
  font-weight: 400;
}

.nav-sub.active {
  font-weight: 600;
}

.sub-dot {
  flex: none;
  width: 5px;
  height: 5px;
  margin: 0 2px 0 12px;
  border-radius: 50%;
  background: var(--color-border-strong);
}

.nav-sub.active .sub-dot {
  background: var(--color-accent-hover);
}

.nav-badge {
  flex: none;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--color-warn);
  color: #fff;
  font-size: var(--fs-12);
  font-weight: 600;
  line-height: 18px;
  text-align: center;
}

/* ── 收起态（图标轨：手动开关或 ≤1024px） ── */
.app-sidebar.collapsed {
  width: var(--rail-w-c);
}

.app-sidebar.collapsed .brand-name,
.app-sidebar.collapsed .grow,
.app-sidebar.collapsed .chev {
  display: none;
}

.app-sidebar.collapsed .sidebar-brand,
.app-sidebar.collapsed .nav-item,
.app-sidebar.collapsed .nav-group {
  justify-content: center;
  padding: 0;
}

.app-sidebar.collapsed .nav-group .chev {
  display: none;
}

/* ── 图标轨的分组弹出层 ── */
.nav-flyout-backdrop {
  position: fixed;
  inset: 0;
  z-index: 1290;
}

.nav-flyout {
  position: fixed;
  left: calc(var(--rail-w-c) + 6px);
  z-index: 1300;
  min-width: 220px;
  max-height: calc(100vh - 24px);
  overflow-y: auto;
  padding: 6px;
  background: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-drawer);
  animation: nav-flyout-in var(--dur) ease-out;
}

.nav-flyout-title {
  padding: 6px 10px;
  font-size: var(--fs-12);
  font-weight: 600;
  letter-spacing: 0.05em;
  color: var(--color-text-muted);
}

.nav-flyout-item {
  width: 100%;
}

@keyframes nav-flyout-in {
  from {
    opacity: 0;
    transform: translateX(-4px);
  }
}

/* ── 移动端（≤720px）：侧栏改为覆盖式抽屉 ── */
.sidebar-backdrop {
  display: none;
}

@media (max-width: 720px) {
  .app-sidebar {
    position: fixed;
    top: 0;
    left: 0;
    height: 100vh;
    width: var(--rail-w);
    z-index: 1200;
    transform: translateX(-100%);
    transition: transform var(--dur) ease;
  }

  /* 抽屉展开时始终全宽（收起态只属于桌面） */
  .app-sidebar.collapsed {
    width: var(--rail-w);
  }

  .app-sidebar.mobile-open {
    transform: translateX(0);
  }

  .sidebar-backdrop {
    display: block;
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.4);
    z-index: 1199;
  }
}
</style>
