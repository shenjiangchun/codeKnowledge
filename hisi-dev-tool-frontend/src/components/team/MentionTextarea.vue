<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { peopleApi, type Person } from '@/api/people'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import { applyMention, filterMentionCandidates, mentionAt, type MentionQuery } from '@/views/team/mention'

/**
 * 多行评论框（v7 试用 P26 / F22 / P14）。
 * - Enter 换行，Ctrl/⌘ + Enter 才发表（以前单行输入框回车即发表）
 * - 输入 @ 弹出成员候选：显示「赵雷（zhaolei）」，选中后插进正文的是 @zhaolei（后端按用户名找被提及的人）
 * - 候选打开时 ↑↓ 选择、Enter / Tab 选中、Esc 关闭
 */
const props = withDefaults(defineProps<{
  modelValue?: string
  placeholder?: string
  disabled?: boolean
  rows?: number
  maxlength?: number
  /** Ctrl/⌘ + Enter 的动作名：评论框是「发表」，描述框是「保存描述」（同一个词会让新用户把评论写进描述） */
  submitLabel?: string
  /** P4 轮：@ 提及候选限这个项目的成员（不给就退化为全平台通讯录） */
  projectId?: string
}>(), { modelValue: '', placeholder: '', disabled: false, rows: 3, maxlength: 4000, submitLabel: '发表', projectId: undefined })
const emit = defineEmits<{
  (e: 'update:modelValue', v: string): void
  /** Ctrl/⌘ + Enter */
  (e: 'submit'): void
}>()

const names = usePeopleNames()
const textarea = ref<HTMLTextAreaElement | null>(null)

/** 当前正文和光标：以输入框里的实时值为准（@ 提示要在父组件更新之前就算出来） */
function current(): { text: string; caret: number } {
  const el = textarea.value
  return el ? { text: el.value, caret: el.selectionStart ?? el.value.length } : { text: props.modelValue, caret: props.modelValue.length }
}

// ── @ 提示 ──
const mention = ref<MentionQuery | null>(null)
const candidates = ref<Person[]>([])
const activeIdx = ref(0)
const searching = ref(false)
/** 刚敲 @ 时给的默认候选（通讯录前几位），只拉一次 */
let defaultPeople: Person[] = []
let seq = 0
let timer: ReturnType<typeof setTimeout> | null = null

const mentionOpen = computed(() => mention.value !== null && candidates.value.length > 0)

function closeMention() {
  mention.value = null
  candidates.value = []
  activeIdx.value = 0
}

function scheduleSearch(q: string) {
  if (timer) clearTimeout(timer)
  timer = setTimeout(() => runSearch(q), 180)
}

async function runSearch(q: string) {
  const my = ++seq
  if (!q && defaultPeople.length) {
    candidates.value = defaultPeople
    return
  }
  searching.value = true
  try {
    const rows = await peopleApi.search(q, 30, props.projectId)
    if (my !== seq) return
    names.prime(rows)
    if (!q) defaultPeople = rows.slice(0, 8)
    candidates.value = q ? filterMentionCandidates(rows, q) : defaultPeople
    activeIdx.value = 0
  } catch {
    if (my === seq) candidates.value = []
  } finally {
    if (my === seq) searching.value = false
  }
}

/** 光标前是不是正在写一个 @：是就记账并去搜候选，不是就关掉 */
function detect() {
  const { text, caret } = current()
  const at = mentionAt(text, caret)
  if (!at) {
    closeMention()
    return
  }
  // 同一个 @ 词、关键字没变：不用重搜（候选还在）
  if (mention.value && mention.value.start === at.start && mention.value.query === at.query) return
  mention.value = at
  candidates.value = []
  scheduleSearch(at.query)
}

function pick(p: Person) {
  const at = mention.value
  if (!at) return
  const { text, caret } = current()
  const next = applyMention(text, caret, at, p.username)
  closeMention()
  emit('update:modelValue', next.text)
  nextTick(() => {
    textarea.value?.focus()
    textarea.value?.setSelectionRange(next.caret, next.caret)
  })
}

function onInput() {
  detect()
}

function onKeydown(e: KeyboardEvent) {
  // Ctrl/⌘ + Enter 发表；普通 Enter 保持换行
  if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
    e.preventDefault()
    if (!props.disabled) emit('submit')
    return
  }
  if (!mentionOpen.value) return
  const n = candidates.value.length
  if (e.key === 'ArrowDown') {
    e.preventDefault()
    activeIdx.value = (activeIdx.value + 1) % n
  } else if (e.key === 'ArrowUp') {
    e.preventDefault()
    activeIdx.value = (activeIdx.value - 1 + n) % n
  } else if (e.key === 'Enter' || e.key === 'Tab') {
    e.preventDefault()
    pick(candidates.value[activeIdx.value])
  } else if (e.key === 'Escape') {
    e.preventDefault()
    closeMention()
  }
}

/** 光标被方向键 / 鼠标挪走了：重新看一眼还在不在 @ 词上 */
function onCaretMove() {
  if (mention.value) detect()
}

onBeforeUnmount(() => {
  if (timer) clearTimeout(timer)
})
</script>

<template>
  <div class="mention-box">
    <textarea
      ref="textarea"
      class="mention-input"
      :value="modelValue"
      :placeholder="placeholder"
      :disabled="disabled"
      :rows="rows"
      :maxlength="maxlength"
      @input="emit('update:modelValue', ($event.target as HTMLTextAreaElement).value); onInput()"
      @keydown="onKeydown"
      @keyup="onCaretMove"
      @click="onCaretMove"
      @blur="closeMention"
    />
    <div v-if="mention && !disabled" class="mention-pop" role="listbox" aria-label="提及成员">
      <div v-if="searching && !candidates.length" class="mention-empty">正在找…</div>
      <div v-else-if="!candidates.length" class="mention-empty">没有匹配的成员（要 @ 到人请写用户名）</div>
      <div
        v-for="(p, i) in candidates"
        :key="String(p.id)"
        class="mention-item"
        :class="{ on: i === activeIdx }"
        role="option"
        :aria-selected="i === activeIdx"
        @mousedown.prevent
        @click="pick(p)"
      >
        <span class="mention-name">{{ p.displayName || p.username }}</span>
        <span v-if="p.displayName" class="mention-username">@{{ p.username }}</span>
        <span v-else class="mention-username">用户名</span>
      </div>
    </div>
    <div class="mention-hint">
      <span>Enter 换行，Ctrl / ⌘ + Enter {{ submitLabel }}；输入 @ 可以提及成员</span>
      <span v-if="modelValue.length">{{ modelValue.length }} 字</span>
    </div>
  </div>
</template>

<style scoped>
.mention-box {
  position: relative;
  width: 100%;
}

.mention-input {
  width: 100%;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color);
  border-radius: var(--radius-sm, 4px);
  background: var(--el-fill-color-blank);
  color: var(--el-text-color-primary);
  font: inherit;
  font-size: var(--fs-14);
  line-height: 1.6;
  resize: vertical;
  box-sizing: border-box;
}

.mention-input:focus {
  outline: none;
  border-color: var(--el-color-primary);
}

.mention-input:disabled {
  background: var(--el-fill-color-light);
  color: var(--el-text-color-placeholder);
}

.mention-pop {
  position: absolute;
  z-index: 20;
  left: 0;
  right: 0;
  /* P4 轮修复：原来 bottom: calc(100% - 30px) 让候选框下沿压回输入框、甚至挡住下方「发表」按钮——
     点发表时点击被候选层吃掉（真机 30 秒无请求）。改为纯上方展开，不覆盖输入框与按钮 */
  bottom: 100%;
  max-height: 220px;
  overflow: auto;
  padding: 4px;
  border: 1px solid var(--el-border-color-light);
  border-radius: var(--radius-sm, 4px);
  background: var(--el-bg-color-overlay);
  box-shadow: var(--el-box-shadow-light);
}

.mention-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 8px;
  border-radius: 4px;
  cursor: pointer;
}

.mention-item.on,
.mention-item:hover {
  background: var(--el-fill-color-light);
}

.mention-name {
  font-size: var(--fs-14);
}

.mention-username {
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.mention-empty {
  padding: 8px;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.mention-hint {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  margin-top: 4px;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  /* P5 轮修复：字数统计层拦截了「发表」按钮点击（B2/B5 两轮复现）——纯展示层，不接指针事件 */
  pointer-events: none;
}
</style>
