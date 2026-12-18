<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import type { SelectInstance } from 'element-plus'
import { peopleApi, type Person } from '@/api/people'
import { collapseSelect } from '@/utils/select'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import UserAvatar from './UserAvatar.vue'

/**
 * 成员选择器（v7.0 体验补全）：下拉 + 远程模糊搜索（用户名 / 姓名子串 / 精确 id），
 * 头像 + 姓名 + 角色/状态标签——取代「请输入用户 ID」这种手输。
 * 有姓名的候选显示成「赵雷（zhaolei）」：v-model 的值仍然是用户 id，身份判断仍然用用户名。
 *
 * - v-model：单选为用户 id 字符串（清空为 null），多选为字符串数组
 * - excludeIds：这些人在下拉里置灰并打上 excludeLabel（如「已在小队」）
 * - preferIds：这些人排在最前并打上 preferLabel（如「项目成员」）
 * - 多选每选一个人就收起下拉：Element Plus 默认保留关键字且不收起，
 *   候选一多下拉层就盖住对话框下方的「角色」「添加」，点按钮会误选到别人
 */
const props = withDefaults(defineProps<{
  modelValue?: string | number | null | (string | number)[]
  multiple?: boolean
  placeholder?: string
  width?: string
  limit?: number
  excludeIds?: (string | number)[]
  excludeLabel?: string
  preferIds?: (string | number)[]
  preferLabel?: string
  /** 父组件已经拿到的人（如项目成员清单）：不必等搜索也能显示——通讯录人多时项目成员未必在默认结果里 */
  knownPeople?: { id: string | number; username: string; displayName?: string; role?: string; status?: string }[]
  disabled?: boolean
  /** P1-10：给了就只搜这个项目的成员（指派/筛选场景），不给走全平台通讯录 */
  projectId?: string
}>(), {
  modelValue: undefined, multiple: false, placeholder: '输入姓名搜索成员', width: '100%', limit: 20,
  excludeIds: () => [], excludeLabel: '已添加', preferIds: () => [], preferLabel: '项目成员',
  knownPeople: () => [], disabled: false,
})
const emit = defineEmits<{
  (e: 'update:modelValue', v: string | null | string[]): void
  (e: 'change', v: string | null | string[]): void
}>()

const names = usePeopleNames()

/** 有姓名时选项文字是「赵雷（zhaolei）」：选中后输入框里显示的也是它 */
function optionLabel(p: Person): string {
  return p.displayName?.trim() ? `${p.displayName.trim()}（${p.username}）` : p.username
}

const results = ref<Person[]>([])
const loading = ref(false)
/** 最近一次搜索词：为空（刚点开）时才把已知的项目成员补进列表，输入了关键字就只看搜索结果 */
let lastQuery = ''
/** 见过的所有人（含已选但不在当前结果里的）：保证已选项始终显示姓名 */
const known = reactive(new Map<string, Person>())

const selectedIds = computed<string[]>(() => {
  if (props.multiple) return (Array.isArray(props.modelValue) ? props.modelValue : []).map(String)
  return props.modelValue === null || props.modelValue === undefined || props.modelValue === ''
    ? [] : [String(props.modelValue)]
})

const excludeSet = computed(() => new Set(props.excludeIds.map(String)))
const preferSet = computed(() => new Set(props.preferIds.map(String)))

function put(rows: Person[]) {
  rows.forEach(r => known.set(String(r.id), r))
  // 这里见过的人（带姓名）顺手记进全站共用的姓名缓存：Issue、小队等页面显示这些人时不必再查
  names.prime(rows)
}

let seq = 0
let timer: ReturnType<typeof setTimeout> | null = null

async function runSearch(q: string) {
  const my = ++seq
  loading.value = true
  try {
    const rows = await peopleApi.search(q, props.limit, props.projectId)
    if (my !== seq) return
    lastQuery = q
    put(rows)
    results.value = rows
  } catch {
    if (my === seq) results.value = []
  } finally {
    if (my === seq) loading.value = false
  }
}

/** el-select 远程搜索入口：输入防抖 200ms */
function remoteMethod(q: string) {
  if (timer) clearTimeout(timer)
  timer = setTimeout(() => runSearch(q.trim()), 200)
}

const loadedOnce = ref(false)
function onVisible(visible: boolean) {
  if (visible && !loadedOnce.value) {
    loadedOnce.value = true
    runSearch('')
  }
}

/** 已选的 id 还不知道是谁（如详情页回显当前负责人）：按精确 id 补一次 */
async function ensureKnown() {
  for (const id of selectedIds.value) {
    if (known.has(id) || !/^\d+$/.test(id)) continue
    try {
      const rows = await peopleApi.search(id, 5)
      put(rows.filter(r => String(r.id) === id))
    } catch { /* 查不到就只显示 id */ }
  }
}

onMounted(ensureKnown)
watch(selectedIds, ensureKnown)
// 父组件给的清单也记进「见过的人」：项目成员不必等搜索结果就能显示
watch(() => props.knownPeople, list => put(list as Person[]), { immediate: true })

const displayOptions = computed<Person[]>(() => {
  const merged = new Map<string, Person>()
  const preferred: Person[] = []
  const rest: Person[] = []
  for (const p of results.value) (preferSet.value.has(String(p.id)) ? preferred : rest).push(p)
  // 通讯录人多时默认只返回前若干条，项目成员可能不在里面：只要是已知的就一定列出来、排在最前
  if (!lastQuery.trim()) {
    for (const id of preferSet.value) {
      const p = known.get(id)
      if (p && !preferred.some(x => String(x.id) === id)) preferred.push(p)
    }
  }
  for (const p of [...preferred, ...rest]) merged.set(String(p.id), p)
  for (const id of selectedIds.value) {
    const p = known.get(id)
    if (!merged.has(id) && p) merged.set(id, p)
  }
  return [...merged.values()]
})

const selectRef = ref<SelectInstance>()

function onUpdate(v: unknown) {
  if (props.multiple) {
    const arr = (Array.isArray(v) ? v : []).map(String)
    emit('update:modelValue', arr)
    emit('change', arr)
    // 等下拉层按新值渲染完再收起；焦点留在输入框，继续输入会重新展开
    nextTick(() => collapseSelect(selectRef.value))
  } else {
    const next = v === undefined || v === '' ? null : String(v)
    emit('update:modelValue', next)
    emit('change', next)
  }
}
</script>

<template>
  <el-select
    ref="selectRef"
    :model-value="multiple ? selectedIds : (selectedIds[0] ?? null)"
    :multiple="multiple"
    :collapse-tags="multiple"
    collapse-tags-tooltip
    :max-collapse-tags="3"
    :reserve-keyword="false"
    filterable
    remote
    :remote-method="remoteMethod"
    :loading="loading"
    :placeholder="placeholder"
    :disabled="disabled"
    :title="placeholder"
    :style="{ width }"
    class="user-picker"
    popper-class="user-picker-popper"
    @update:model-value="onUpdate"
    @visible-change="onVisible"
  >
    <el-option
      v-for="p in displayOptions"
      :key="String(p.id)"
      :value="String(p.id)"
      :label="optionLabel(p)"
      :disabled="excludeSet.has(String(p.id))"
    >
      <span class="up-opt">
        <UserAvatar :name="p.displayName || p.username" :size="20" />
        <span class="up-name">
          <span v-if="p.displayName" class="up-display">{{ p.displayName }}</span>
          <span v-if="p.displayName" class="up-sep">·</span>
          <span :class="p.displayName ? 'up-username' : ''">{{ p.username }}</span>
        </span>
        <span v-if="preferSet.has(String(p.id))" class="up-tag ok">{{ preferLabel }}</span>
        <span v-if="p.role === 'ADMIN'" class="up-tag">管理员</span>
        <span v-if="p.status !== 'ACTIVE'" class="up-tag warn">待激活</span>
        <span v-if="excludeSet.has(String(p.id))" class="up-tag muted">{{ excludeLabel }}</span>
      </span>
    </el-option>
    <template #empty>
      <p class="up-empty">{{ loading ? '搜索中…' : '没有匹配的成员' }}</p>
    </template>
  </el-select>
</template>

<style scoped>
.up-opt {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.up-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.up-username {
  color: var(--color-text-muted);
}

/* 姓名与用户名之间的分隔点：以前两个词直接并排同色，读起来像粘连的一个词（2026-12-16 复测） */
.up-sep {
  flex: none;
  margin: 0 2px;
  color: var(--color-text-muted);
  opacity: 0.7;
}

.up-tag {
  flex: none;
  padding: 0 6px;
  border-radius: 9px;
  font-size: var(--fs-12);
  line-height: 18px;
  color: var(--color-text-muted);
  background: var(--color-surface-2);
}

.up-tag.ok {
  color: var(--color-success);
  background: var(--color-success-soft);
}

.up-tag.warn {
  color: var(--color-warn);
  background: var(--color-warn-soft);
}

.up-empty {
  margin: 0;
  padding: 12px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}
</style>
