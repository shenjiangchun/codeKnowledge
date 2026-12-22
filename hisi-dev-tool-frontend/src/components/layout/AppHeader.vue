<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { Menu, Search, Bell, Loading, QuestionFilled } from '@element-plus/icons-vue'
import UserDropdown from '@/components/auth/UserDropdown.vue'
import CommandPalette from './CommandPalette.vue'
import CenterDrawer from './CenterDrawer.vue'
import ProjectSwitchDrawer from './ProjectSwitchDrawer.vue'
import HelpDialog from './HelpDialog.vue'
import { useShell } from '@/composables/useShell'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { pendingItems, runningItems } from '@/api/center'

/**
 * V3 顶栏：项目切换（在看）/ Ctrl+K 面板 / 待确认徽章 / 运行中徽章 / 头像菜单。
 * 徽章轮询聚合接口 /api/center（30s），登录后才启动。
 */
const shell = useShell()
const authStore = useAuthStore()
const appStore = useAppStore()

// v7.0 M5.1：移动端菜单按钮（≤720px 时顶栏菜单键同时开抽屉）
const emit = defineEmits<{ (e: 'toggle-menu'): void }>()

const inboxOpen = ref(false)
const helpOpen = ref(false)
const trayOpen = ref(false)
// 命令面板与「分析项目」抽屉的开关放在共享状态里：首页能直接拉起搜索，侧栏置灰的分析项被点击时也能打开抽屉
const paletteOpen = shell.paletteOpen
const projectOpen = shell.projectOpen

const pendingCount = ref(0)
const runningCount = ref(0)

const scopeName = computed(() => {
  const n = appStore.selectedProjects.length
  if (n === 0) return '未选择'
  if (n === 1) return appStore.selectedProjects[0].name
  return `${appStore.selectedProjects[0].name} 等 ${n} 个项目`
})

function toggleRail() {
  shell.railCollapsed.value = !shell.railCollapsed.value
}

function openProject() {
  projectOpen.value = true
}

let timer: ReturnType<typeof setInterval> | null = null
let fetching = false

async function refreshCenter() {
  if (!authStore.isLoggedIn || fetching) return
  fetching = true
  try {
    const [pending, running] = await Promise.all([pendingItems(), runningItems()])
    pendingCount.value = pending.length
    runningCount.value = running.length
  } catch {
    /* 后端不可用时静默，下个周期重试 */
  } finally {
    fetching = false
  }
}

function onGlobalKeydown(e: KeyboardEvent) {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    paletteOpen.value = true
  }
}

onMounted(() => {
  window.addEventListener('keydown', onGlobalKeydown)
  refreshCenter()
  timer = setInterval(refreshCenter, 30_000)
})

onUnmounted(() => {
  window.removeEventListener('keydown', onGlobalKeydown)
  if (timer) clearInterval(timer)
})

watch(() => authStore.isLoggedIn, (v) => {
  if (v) refreshCenter()
})

// P8 修复（2026-12-22）：徽标与抽屉内容不同步——徽标按 30s 轮询，抽屉打开时现拉，条目在两次之间
// 被处理掉就会出现「徽标 1、抽屉空」。抽屉开关时立刻重拉一次，两者口径同源。
watch([inboxOpen, trayOpen], () => {
  if (authStore.isLoggedIn) refreshCenter()
})
</script>

<template>
  <el-header class="app-header">
    <button class="tb-btn menu-btn" type="button" aria-label="收起/展开导航"
            @click="toggleRail(); emit('toggle-menu')">
      <el-icon><Menu /></el-icon>
    </button>

    <button class="tb-btn bordered proj-switch" type="button" title="选择要分析的代码仓库（代码图谱、架构诊断、变更评估的数据范围）" @click="openProject">
      <i class="proj-dot" aria-hidden="true"></i>
      <span class="scope-kind">分析项目</span>
      <span class="path">{{ scopeName }}</span>
      <svg class="chev" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
        <path d="m7 10 5 5 5-5" />
      </svg>
    </button>

    <span class="spring"></span>

    <button class="tb-btn" type="button" @click="paletteOpen = true">
      <el-icon><Search /></el-icon>
      <span class="lbl">搜索</span>
      <kbd>Ctrl K</kbd>
    </button>

    <button class="tb-btn" type="button" title="帮助：关键概念与常见问题" @click="helpOpen = true">
      <el-icon><QuestionFilled /></el-icon>
      <span class="lbl">帮助</span>
    </button>

    <button class="tb-btn" type="button" title="待确认中心：只统计与你和你的项目有关、需要你处理的事项" @click="inboxOpen = true">
      <el-icon><Bell /></el-icon>
      <span class="lbl">待确认</span>
      <span v-if="pendingCount > 0" class="count warn">{{ pendingCount }}</span>
    </button>

    <button class="tb-btn" type="button" title="运行托盘：进行中/排队中的任务（按归属过滤）" @click="trayOpen = true">
      <el-icon><Loading /></el-icon>
      <span class="lbl">运行中</span>
      <span v-if="runningCount > 0" class="count">{{ runningCount }}</span>
    </button>

    <UserDropdown />
  </el-header>

  <CommandPalette v-model="paletteOpen" />
  <HelpDialog v-model="helpOpen" />
  <CenterDrawer v-model="inboxOpen" kind="pending" />
  <CenterDrawer v-model="trayOpen" kind="running" />
  <ProjectSwitchDrawer v-model="projectOpen" />
</template>

<style scoped>
.app-header {
  background: var(--color-surface);
  border-bottom: 1px solid var(--color-border);
  padding: 0 24px 0 16px;
  height: var(--topbar-h);
  display: flex;
  align-items: center;
  gap: 8px;
}

/* ── V3 顶栏按钮 ── */
.tb-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  min-width: 32px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--color-text-primary);
  font: inherit;
  font-size: var(--fs-14);
  font-weight: 500;
  letter-spacing: 0.02em;
  cursor: pointer;
  white-space: nowrap;
}

.tb-btn:hover {
  background: var(--color-surface-2);
}

.tb-btn.bordered {
  border-color: var(--color-border-strong);
}

.tb-btn .count {
  display: inline-grid;
  place-items: center;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--color-ink);
  color: #fff;
  font-size: var(--fs-12);
  font-weight: 500;
  line-height: 1;
}

.tb-btn .count.warn {
  background: var(--color-warn);
}

.tb-btn kbd {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  padding: 1px 5px;
  border: 1px solid var(--color-border-strong);
  border-radius: 4px;
  background: var(--color-surface);
}

.proj-switch {
  max-width: 360px;
}

/* 与侧栏的「团队项目」区分开：顶栏这个是代码仓库范围 */
.scope-kind {
  flex: none;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.proj-dot {
  width: 8px;
  height: 8px;
  border-radius: 2px;
  background: var(--color-ink);
  flex: none;
}

.proj-switch .path {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.chev {
  width: 12px;
  height: 12px;
  color: var(--color-icon);
  flex: none;
}

.spring {
  flex: 1;
  min-width: 0;
}

@media (max-width: 1024px) {
  .tb-btn .lbl,
  .tb-btn kbd,
  .scope-kind {
    display: none;
  }

  .app-header {
    padding: 0 8px;
    gap: 4px;
  }

  .proj-switch .path {
    max-width: 120px;
  }
}
</style>
