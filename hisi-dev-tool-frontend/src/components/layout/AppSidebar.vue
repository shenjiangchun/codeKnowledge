<script setup lang="ts">
import {
  Document, Folder, Shop, DataAnalysis, Setting, Cpu, MagicStick, Connection,
  User, Tools, ChatDotRound, HomeFilled, TrendCharts, Files, EditPen, Collection,
  DataLine, Message, Timer,
} from '@element-plus/icons-vue'
import { useRoute } from 'vue-router'
import { computed } from 'vue'
import type { Component } from 'vue'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import { useShell } from '@/composables/useShell'

// 菜单 key 与 availableMenus 对齐（stores/app.ts）
type MenuKey = 'log-analysis' | 'project-management' | 'prompt-config' | 'glossary' | 'skill-market'
  | 'kg-skills-kit' | 'knowledge-graph' | 'architecture-diagnosis' | 'settings' | 'apm-debug'
  | 'ram' | 'ram-demand' | 'ram-status' | 'ram-chat' | 'merge-analysis' | 'workbench'
  | 'runtimes' | 'sessions' | 'usage' | 'schedules' | 'plugins' | 'team-skills'
  | 'squads' | 'docs' | 'seats' | 'workspaces' | 'webhooks'

interface MenuItem {
  index: string
  title: string
  icon: Component
  menuKey: MenuKey
}

/** V3 五导航组：工作台 / 项目洞察 / 问题诊断 / 变更评估 / 平台管理 */
const baseGroups: { label: string; items: MenuItem[] }[] = [
  {
    label: '工作台',
    items: [
      { index: '/workbench', title: '工作台', icon: HomeFilled, menuKey: 'workbench' },
      { index: '/team/debt-board', title: '技术债看板', icon: DataLine, menuKey: 'workbench' },
      { index: '/team/inbox', title: '收件箱', icon: Message, menuKey: 'workbench' },
      { index: '/team/agents', title: '智能体', icon: User, menuKey: 'workbench' },
      { index: '/team/sessions', title: '会话', icon: ChatDotRound, menuKey: 'sessions' },
      { index: '/team/usage', title: '用量', icon: TrendCharts, menuKey: 'usage' },
      { index: '/ram/chat', title: 'Agent 会话', icon: ChatDotRound, menuKey: 'ram-chat' },
    ],
  },
  {
    label: '项目洞察',
    items: [
      { index: '/ram/status', title: '项目现状', icon: TrendCharts, menuKey: 'ram-status' },
      { index: '/architecture', title: '架构诊断', icon: Connection, menuKey: 'architecture-diagnosis' },
      { index: '/knowledge-graph', title: '代码图谱', icon: DataAnalysis, menuKey: 'knowledge-graph' },
    ],
  },
  {
    label: '问题诊断',
    items: [
      { index: '/log-analysis', title: '诊断报告', icon: Document, menuKey: 'log-analysis' },
      { index: '/apm-debug', title: 'APM 调试', icon: Cpu, menuKey: 'apm-debug' },
    ],
  },
  {
    label: '变更评估',
    items: [
      { index: '/ram', title: '需求分析', icon: MagicStick, menuKey: 'ram-demand' },
      { index: '/merge-analysis', title: '合入分析', icon: Files, menuKey: 'merge-analysis' },
    ],
  },
  {
    label: '平台管理',
    items: [
      { index: '/project', title: '项目管理', icon: Folder, menuKey: 'project-management' },
      { index: '/admin/projects', title: '项目接入', icon: Folder, menuKey: 'project-management' },
      { index: '/team/runtimes', title: '运行时', icon: Cpu, menuKey: 'runtimes' },
      { index: '/team/schedules', title: '定时自动化', icon: Timer, menuKey: 'schedules' },
      { index: '/team/squads', title: '小队', icon: User, menuKey: 'squads' },
      { index: '/team/docs', title: '协作文档', icon: Document, menuKey: 'docs' },
      { index: '/team/workspaces', title: '工作区', icon: Folder, menuKey: 'workspaces' },
      { index: '/team/webhooks', title: 'Webhook', icon: DataLine, menuKey: 'webhooks' },
      { index: '/team/seats', title: '席位', icon: Setting, menuKey: 'seats' },
      { index: '/skill-market', title: '技能市场', icon: Shop, menuKey: 'skill-market' },
      { index: '/team/skills', title: '技能库', icon: Shop, menuKey: 'team-skills' },
      { index: '/team/plugins', title: '插件', icon: MagicStick, menuKey: 'plugins' },
      { index: '/kg-skills-kit', title: 'KG 套件', icon: Tools, menuKey: 'kg-skills-kit' },
      { index: '/prompt-config', title: '提示词', icon: EditPen, menuKey: 'prompt-config' },
      { index: '/glossary', title: '术语', icon: Collection, menuKey: 'glossary' },
      { index: '/settings', title: '设置', icon: Setting, menuKey: 'settings' },
    ],
  },
]

const route = useRoute()
const appStore = useAppStore()
const authStore = useAuthStore()
// 顶层解构:模板里 railCollapsed 才会被自动解包(嵌套在 shell 对象里不会,曾导致恒真恒收起)
const { railCollapsed } = useShell()

// v7.0 M5.1：移动端抽屉（≤720px 覆盖式展开；点击遮罩关闭）
defineProps<{ mobileOpen?: boolean }>()
const emit = defineEmits<{ (e: 'close'): void }>()

/** 不可用菜单保留可见但禁用（提示先选项目），管理员在平台管理组拼接用户管理 */
const groups = computed(() => {
  const gs = baseGroups.map(g => ({
    label: g.label,
    items: g.items.map(item => ({
      ...item,
      disabled: !appStore.availableMenus[item.menuKey],
    })),
  }))
  if (authStore.isAdmin) {
    gs[gs.length - 1].items.push({
      index: '/admin/users',
      title: '用户管理',
      icon: User,
      menuKey: 'settings' as MenuKey,
      disabled: false,
    })
  }
  return gs
})

function isActive(item: MenuItem): boolean {
  // /ram 家族有 5 个页面分属 3 个导航项(/ram/chat=Agent 会话、/ram/status*=项目现状、其余=需求分析),
  // 单纯 startsWith('/ram') 会让它们同时高亮;更具体的路径优先匹配,再退回前缀匹配
  const p = route.path
  if (item.index === '/ram') {
    return p === '/ram' || p.startsWith('/ram/new') || p.startsWith('/ram/draft') || p.startsWith('/ram/graph') || p.startsWith('/ram/phase2')
  }
  if (item.index === '/ram/status') {
    return p.startsWith('/ram/status')
  }
  if (item.index === '/ram/chat') {
    return p.startsWith('/ram/chat')
  }
  return p.startsWith(item.index) || p === item.index
}
</script>

<template>
  <aside class="app-sidebar" :class="{ collapsed: railCollapsed, 'mobile-open': mobileOpen }">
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
    <nav class="sidebar-nav">
      <template v-for="group in groups" :key="group.label">
        <div class="nav-group-label">{{ group.label }}</div>
        <router-link
          v-for="item in group.items"
          :key="item.index"
          :to="item.index"
          class="nav-item"
          :class="{ active: isActive(item), disabled: item.disabled }"
          :tabindex="item.disabled ? -1 : 0"
          @click.prevent="item.disabled ? undefined : undefined"
        >
          <el-icon><component :is="item.icon" /></el-icon>
          <span class="grow">{{ item.title }}</span>
        </router-link>
      </template>
    </nav>
  </aside>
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

/* v7.0 M5.1：移动端（≤720px）侧栏改为覆盖式抽屉 */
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

/* ── 品牌区 ── */
.sidebar-brand {
  height: var(--topbar-h);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 12px 0 16px;
  border-bottom: 1px solid var(--color-border);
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
  padding: 10px 8px;
  scrollbar-width: thin;
}

.nav-group-label {
  padding: 14px 10px 6px;
  font-size: var(--fs-12);
  font-weight: 600;
  letter-spacing: 0.05em;
  color: var(--color-text-muted);
  white-space: nowrap;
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

.nav-item.disabled {
  opacity: 0.4;
  pointer-events: none;
  cursor: not-allowed;
}

.nav-item:focus-visible {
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

/* ── 收起态（手动开关或 ≤1024px 自动） ── */
.app-sidebar.collapsed {
  width: var(--rail-w-c);
}

.app-sidebar.collapsed .brand-name,
.app-sidebar.collapsed .nav-group-label,
.app-sidebar.collapsed .grow {
  display: none;
}

.app-sidebar.collapsed .sidebar-brand {
  padding: 0 0 0 17px;
}

.app-sidebar.collapsed .nav-item {
  justify-content: center;
  padding: 0;
}

@media (max-width: 1024px) {
  .app-sidebar {
    width: var(--rail-w-c);
  }

  .app-sidebar .brand-name,
  .app-sidebar .nav-group-label,
  .app-sidebar .grow {
    display: none;
  }

  .app-sidebar .sidebar-brand {
    padding: 0 0 0 17px;
  }

  .app-sidebar .nav-item {
    justify-content: center;
    padding: 0;
  }
}

/* v7.0 M5.1：移动端抽屉展开时强制全宽 + 标签可见（置于 collapsed 规则之后才能覆盖） */
@media (max-width: 720px) {
  .app-sidebar.collapsed {
    width: var(--rail-w);
  }

  .app-sidebar.collapsed .brand-name,
  .app-sidebar.collapsed .nav-group-label,
  .app-sidebar.collapsed .grow {
    display: inline-block;
  }

  .app-sidebar.collapsed .nav-item {
    justify-content: flex-start;
    padding: 0 12px 0 16px;
  }
}
</style>
