<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useShell } from '@/composables/useShell'
import { HOME_ITEM, NAV_GROUPS } from './nav'

/**
 * Ctrl+K 命令面板（V3 palette）：跳转页面 + 常用「新建」入口。
 * 导航项来自 ./nav.ts（与侧栏同一份模型，按分组展示、按角色过滤）；
 * 搜索匹配 标题 / 路径 / 一句话说明。↑↓ 移动、Enter 跳转、Esc 关闭。
 * 全局快捷键监听在 AppHeader。
 */
const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const router = useRouter()
const authStore = useAuthStore()
const { pendingCreate } = useShell()
const query = ref('')
const activeIndex = ref(0)

interface PaletteEntry {
  title: string
  /** 右侧的灰字：跳转类是路径，动作类是一句话 */
  hint: string
  to: string
  group: string
  /** 悬停提示：这个页面 / 动作是干什么的（一句话说明） */
  desc?: string
  /** 额外可搜索的词（别名 / 说明）；只用来匹配，不展示 */
  keywords?: string
}

/** 「新建」类动作：带 ?new=1 深链，目标页落地即打开新建对话框 */
const actionEntries = computed<PaletteEntry[]>(() => {
  const actions: PaletteEntry[] = [
    { title: '新建 Issue', hint: '提一个缺陷、需求或技术债', to: '/team/issues?new=1', group: '新建', keywords: 'issue 工单 task 缺陷 需求' },
    { title: '新建协作文档', hint: '团队共享文档', to: '/team/docs?new=1', group: '新建', keywords: 'doc 文档' },
    { title: '新建小队', hint: '项目内的成员分组', to: '/team/squads?new=1', group: '新建', keywords: 'squad 小队' },
    { title: '新建智能体', hint: '配置一个智能体', to: '/team/agents?new=1', group: '新建', keywords: 'agent 智能体' },
  ]
  if (authStore.isAdmin) {
    actions.push(
      { title: '新建团队项目', hint: '注册一个团队项目', to: '/admin/projects?new=1', group: '新建', keywords: 'project 项目' },
      { title: '邀请成员', hint: '建账号、发邀请链接', to: '/admin/users?new=1', group: '新建', keywords: '用户 user 成员 邀请' },
      { title: '新建需求分析', hint: '需求影响分析', to: '/ram/new', group: '新建', keywords: 'ram 需求' },
      { title: '新建项目现状分析', hint: '项目现状梳理', to: '/ram/status/new', group: '新建', keywords: 'ram status 现状' },
      { title: '新建合入分析', hint: '合入影响面', to: '/merge-analysis/new', group: '新建', keywords: 'merge 合入' },
    )
  }
  return actions
})

const navEntries = computed<PaletteEntry[]>(() => {
  const out: PaletteEntry[] = [{
    title: HOME_ITEM.title, hint: HOME_ITEM.index, to: HOME_ITEM.index, group: '首页', desc: HOME_ITEM.hint,
  }]
  for (const g of NAV_GROUPS) {
    if (g.adminOnly && !authStore.isAdmin) continue
    for (const item of g.items) {
      // 仅管理员的页面对成员不出现在面板里
      if (item.adminOnly && !authStore.isAdmin) continue
      out.push({
        title: item.title, hint: item.index, to: item.index, group: g.label, desc: item.hint,
        keywords: `${item.hint} ${g.label}${item.aliases ? ' ' + item.aliases : ''}`,
      })
    }
  }
  return out
})

const filtered = computed(() => {
  const seen = new Set<string>()
  const all: PaletteEntry[] = []
  for (const e of [...actionEntries.value, ...navEntries.value]) {
    // 动作里的「新建 …」指向仅管理员的页面，按角色过滤
    if (!authStore.isAdmin && router.resolve(e.to).meta.requiresAdmin) continue
    if (seen.has(e.to)) continue
    seen.add(e.to)
    all.push(e)
  }
  // 空格分开的几个词都要命中（「Agent 会话」「知识图谱 分析」这样照旧名字找也找得到）
  const tokens = query.value.trim().toLowerCase().split(/\s+/).filter(Boolean)
  if (!tokens.length) return all
  return all.filter((e) => {
    const hay = (e.title + ' ' + e.hint + ' ' + (e.desc ?? '') + ' ' + (e.keywords ?? '')).toLowerCase()
    return tokens.every(t => hay.includes(t))
  })
})

/** 无关键字时按分组分段展示（每段第一项前插一个组头） */
type PaletteRow = { kind: 'head'; label: string } | { kind: 'item'; entry: PaletteEntry; index: number }

const grouped = computed<PaletteRow[]>(() => {
  const list: PaletteRow[] = []
  let last = ''
  filtered.value.forEach((entry, index) => {
    if (entry.group !== last) {
      list.push({ kind: 'head', label: entry.group })
      last = entry.group
    }
    list.push({ kind: 'item', entry, index })
  })
  return list
})

const inputRef = ref<HTMLInputElement | null>(null)
const listRef = ref<HTMLElement | null>(null)

// ── 高亮归谁管：鼠标真的挪动了才按指针所在的项高亮；键盘按过之后以键盘为准 ──
// 不能用 mouseenter：列表重排（输入关键字）或滚动（↑↓ 把选中项滚进可视区）时指针没动，
// 底下却换了一项，照样触发 mouseenter，高亮就被「停在那儿的鼠标」抢走。
const MOUSE_TAKEOVER_PX = 4
/** 最近一次看到的指针位置（面板打开期间） */
let pointer: { x: number; y: number } | null = null
/** 上一次「归属权」变更（鼠标接管、按了方向键、面板刚打开）时的指针位置：离它够远才算真移动 */
let anchor: { x: number; y: number } | null = null

function resetPointer() {
  pointer = null
  anchor = null
}

function onListMousemove(e: MouseEvent) {
  const x = e.clientX
  const y = e.clientY
  // 第一次只记位置：面板刚弹出来时指针底下换了一项，不算移动
  if (!pointer) {
    pointer = { x, y }
    anchor = { x, y }
    return
  }
  pointer = { x, y }
  if (anchor && Math.abs(x - anchor.x) < MOUSE_TAKEOVER_PX && Math.abs(y - anchor.y) < MOUSE_TAKEOVER_PX) return
  // 真的挪动了：从这里重新量（慢速挪动累计够了同样算）
  anchor = { x, y }
  const item = (e.target as HTMLElement | null)?.closest?.<HTMLElement>('.palette-item')
  if (item) activeIndex.value = Number(item.dataset.index)
}

function close() {
  emit('update:modelValue', false)
}

/** 「?new=1」的入口改为跨页请求（见 useShell.pendingCreate）：目标页落地即弹新建对话框，URL 保持干净 */
function go(entry: PaletteEntry) {
  close()
  const [path, query] = entry.to.split('?')
  if (query === 'new=1') {
    pendingCreate.value = path
    router.push(path)
    return
  }
  router.push(entry.to)
}

/** 键盘把选中项挪走后，让它留在可视区里 */
async function revealActive() {
  await nextTick()
  const el = listRef.value?.querySelector<HTMLElement>('.palette-item.active')
  // happy-dom 等环境没有 scrollIntoView：没有就跳过（只是不滚动，不影响选中）
  if (typeof el?.scrollIntoView === 'function') el.scrollIntoView({ block: 'nearest' })
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    e.preventDefault()
    close()
  } else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault()
    // 一按键盘就以键盘为准：之后鼠标要从它现在的位置真的挪开才重新接管
    anchor = pointer ? { ...pointer } : null
    const step = e.key === 'ArrowDown' ? 1 : -1
    const next = Math.min(Math.max(activeIndex.value + step, 0), filtered.value.length - 1)
    if (next === activeIndex.value) return // 已经到头：选中项没动，不用滚
    activeIndex.value = next
    revealActive()
  } else if (e.key === 'Enter') {
    e.preventDefault()
    const entry = filtered.value[activeIndex.value]
    if (entry) go(entry)
  }
}

watch(
  () => props.modelValue,
  async (open) => {
    if (open) {
      query.value = ''
      activeIndex.value = 0
      resetPointer()
      await nextTick()
      inputRef.value?.focus()
    }
  },
)

watch(filtered, () => {
  if (activeIndex.value >= filtered.value.length) activeIndex.value = 0
})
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
            placeholder="搜索页面、功能，或输入「新建 …」"
            @keydown="onKeydown"
          />
          <kbd>Esc</kbd>
        </div>
        <div ref="listRef" class="palette-list" role="listbox" @mousemove="onListMousemove">
          <template v-for="row in grouped" :key="row.kind === 'head' ? 'h:' + row.label : 'i:' + row.entry.to">
            <div v-if="row.kind === 'head'" class="palette-head">{{ row.label }}</div>
            <button
              v-else
              class="palette-item"
              :class="{ active: row.index === activeIndex }"
              type="button"
              role="option"
              :aria-selected="row.index === activeIndex"
              :data-index="row.index"
              :title="row.entry.desc ?? row.entry.hint"
              @click="go(row.entry)"
            >
              <span class="palette-title">{{ row.entry.title }}</span>
              <span class="palette-hint">{{ row.entry.hint }}</span>
            </button>
          </template>
          <div v-if="filtered.length === 0" class="palette-empty">没有匹配的页面或功能</div>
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
  max-height: 440px;
  overflow-y: auto;
  padding: 6px;
  scrollbar-width: thin;
}

.palette-head {
  padding: 8px 10px 4px;
  font-size: var(--fs-12);
  font-weight: 600;
  letter-spacing: 0.05em;
  color: var(--color-text-muted);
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
