<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

/**
 * Ctrl+K 命令面板（V3 palette）：路由导航 + 常用新建入口。
 * ↑↓ 移动、Enter 跳转、Esc 关闭。全局快捷键监听在 AppHeader。
 */
const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const router = useRouter()
const authStore = useAuthStore()
const query = ref('')
const activeIndex = ref(0)

interface PaletteEntry {
  title: string
  hint: string
  to: string
}

const staticEntries: PaletteEntry[] = [
  { title: '新建需求分析', hint: '/ram/new', to: '/ram/new' },
  { title: '新建项目现状分析', hint: '/ram/status/new', to: '/ram/status/new' },
  { title: '新建合入分析', hint: '/merge-analysis/new', to: '/merge-analysis/new' },
  { title: '日志检索', hint: '/log-analysis', to: '/log-analysis' },
]

const routeEntries = computed<PaletteEntry[]>(() => {
  const seen = new Set<string>()
  const out: PaletteEntry[] = []
  for (const r of router.getRoutes()) {
    const title = r.meta?.title as string | undefined
    if (!title || seen.has(title)) continue
    // 带路径参数的详情页(报告详情/RAM 草稿/Phase2/影响图谱…)需要具体 id 才能打开,
    // 从面板直接跳会落到字面 :id 路由上报 404——这些只从各自的列表页进入,不进导航面板
    if (r.path.includes(':')) continue
    // Diff 预览 / 影响分析结果 同理:依赖上一步写入的状态,没有独立入口
    if (r.path === '/merge-analysis/diff' || r.path === '/merge-analysis/result') continue
    // 仅管理员的页面（发起分析等写入口，路由守卫 requiresAdmin）对成员不出现在面板里
    if (!authStore.isAdmin && r.meta?.requiresAdmin) continue
    seen.add(title)
    out.push({ title, hint: r.path, to: r.path })
  }
  return out
})

const filtered = computed(() => {
  // 固定入口里的「新建 …」与路由表里的同名页面指向同一地址，按 to 去重（固定入口在前），否则每项会出现两次
  const seen = new Set<string>()
  const all: PaletteEntry[] = []
  for (const e of [...staticEntries, ...routeEntries.value]) {
    // 固定入口里的「新建 …」指向仅管理员的页面，同样按角色过滤
    if (!authStore.isAdmin && router.resolve(e.to).meta.requiresAdmin) continue
    if (seen.has(e.to)) continue
    seen.add(e.to)
    all.push(e)
  }
  const q = query.value.trim().toLowerCase()
  if (!q) return all
  return all.filter(e => e.title.toLowerCase().includes(q) || e.hint.toLowerCase().includes(q))
})

const inputRef = ref<HTMLInputElement | null>(null)

watch(
  () => props.modelValue,
  async (open) => {
    if (open) {
      query.value = ''
      activeIndex.value = 0
      await nextTick()
      inputRef.value?.focus()
    }
  },
)

watch(filtered, () => {
  if (activeIndex.value >= filtered.value.length) activeIndex.value = 0
})

function close() {
  emit('update:modelValue', false)
}

function go(entry: PaletteEntry) {
  close()
  router.push(entry.to)
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    e.preventDefault()
    close()
  } else if (e.key === 'ArrowDown') {
    e.preventDefault()
    activeIndex.value = Math.min(activeIndex.value + 1, filtered.value.length - 1)
  } else if (e.key === 'ArrowUp') {
    e.preventDefault()
    activeIndex.value = Math.max(activeIndex.value - 1, 0)
  } else if (e.key === 'Enter') {
    e.preventDefault()
    const entry = filtered.value[activeIndex.value]
    if (entry) go(entry)
  }
}
</script>

<template>
  <Teleport to="body">
    <div v-if="modelValue" class="palette-scrim" @click="close">
      <div class="palette" role="dialog" aria-label="命令面板" @click.stop>
        <div class="palette-input">
          <svg class="palette-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
            <circle cx="11" cy="11" r="7" />
            <path d="m21 21-4.3-4.3" />
          </svg>
          <input
            ref="inputRef"
            v-model="query"
            type="text"
            placeholder="搜索页面或输入命令…"
            @keydown="onKeydown"
          />
          <kbd>Esc</kbd>
        </div>
        <div class="palette-list">
          <button
            v-for="(entry, i) in filtered"
            :key="entry.hint"
            class="palette-item"
            :class="{ active: i === activeIndex }"
            type="button"
            @mouseenter="activeIndex = i"
            @click="go(entry)"
          >
            <span class="palette-title">{{ entry.title }}</span>
            <span class="palette-hint">{{ entry.hint }}</span>
          </button>
          <div v-if="filtered.length === 0" class="palette-empty">无匹配结果</div>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.palette-scrim {
  position: fixed;
  inset: 0;
  background: rgba(21, 25, 31, 0.32);
  z-index: 2000;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding-top: 60px;
  animation: palette-fade var(--dur) ease-out;
}

.palette {
  width: 560px;
  max-width: calc(100% - 24px);
  background: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-drawer);
  overflow: hidden;
}

.palette-input {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 14px;
  height: 46px;
  border-bottom: 1px solid var(--color-border);
}

.palette-icon {
  width: 16px;
  height: 16px;
  color: var(--color-icon);
  flex: none;
}

.palette-input input {
  flex: 1;
  border: 0;
  outline: 0;
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-primary);
}

.palette-input kbd {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  padding: 1px 5px;
  border: 1px solid var(--color-border-strong);
  border-radius: 4px;
  background: var(--color-surface);
}

.palette-list {
  max-height: 340px;
  overflow-y: auto;
  padding: 6px;
  scrollbar-width: thin;
}

.palette-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  padding: 9px 10px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-primary);
  text-align: left;
  cursor: pointer;
}

.palette-item.active {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.palette-hint {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  flex: none;
}

.palette-empty {
  padding: 24px 10px;
  text-align: center;
  color: var(--color-text-muted);
  font-size: var(--fs-12);
}

@keyframes palette-fade {
  from { opacity: 0; }
}
</style>
