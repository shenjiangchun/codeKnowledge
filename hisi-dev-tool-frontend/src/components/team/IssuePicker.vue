<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { issueApi, type TeamIssue } from '@/api/issue'

const STATUS_LABEL: Record<string, string> = {
  backlog: '待规划', todo: '待办', in_progress: '进行中', in_review: '评审中', done: '已完成',
}
const STATUS_TAG: Record<string, string> = {
  backlog: 'info', todo: 'danger', in_progress: 'primary', in_review: 'warning', done: 'success',
}

/**
 * issue 选择器（v7.0 体验补全）：下拉 + 模糊搜索（#序号 / 序号 / 标题 / 描述），
 * 取代「请输入 issue ID」。v-model 为 issue 的 id 字符串（清空为 null）——
 * 依赖、小队归属等接口要的都是 id 而不是项目内序号。
 * excludeId：排除自身（给 issue 建依赖时选目标）。
 */
const props = withDefaults(defineProps<{
  modelValue?: string | number | null
  projectId: string
  placeholder?: string
  width?: string
  limit?: number
  excludeId?: string | number | null
  disabled?: boolean
}>(), {
  modelValue: null, placeholder: '搜索 issue：#序号 或标题', width: '100%', limit: 20,
  excludeId: null, disabled: false,
})
const emit = defineEmits<{
  (e: 'update:modelValue', v: string | null): void
  (e: 'change', v: string | null, issue: TeamIssue | null): void
}>()

const results = ref<TeamIssue[]>([])
const loading = ref(false)
const known = reactive(new Map<string, TeamIssue>())

const selectedId = computed(() => props.modelValue === null || props.modelValue === undefined || props.modelValue === ''
  ? null : String(props.modelValue))

function put(rows: TeamIssue[]) {
  rows.forEach(r => known.set(String(r.id), r))
}

let seq = 0
let timer: ReturnType<typeof setTimeout> | null = null

async function runSearch(q: string) {
  if (!props.projectId) return
  const my = ++seq
  loading.value = true
  try {
    const rows = await issueApi.search(props.projectId, q, { excludeId: props.excludeId ?? undefined, limit: props.limit })
    if (my !== seq) return
    put(rows)
    results.value = rows
  } catch {
    if (my === seq) results.value = []
  } finally {
    if (my === seq) loading.value = false
  }
}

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

/** 切换项目后旧结果作废 */
watch(() => props.projectId, () => {
  results.value = []
  loadedOnce.value = false
})

/** 回显：已有值但还不知道是哪条（如关系列表的编辑态）时按 id 精确补一次 */
async function ensureKnown() {
  const id = selectedId.value
  if (!id || known.has(id) || !props.projectId || !/^\d+$/.test(id)) return
  try {
    const rows = await issueApi.search(props.projectId, id, { limit: 5 })
    put(rows.filter(r => String(r.id) === id))
  } catch { /* 查不到就只显示 id */ }
}

onMounted(ensureKnown)
watch([selectedId, () => props.projectId], ensureKnown)

const displayOptions = computed<TeamIssue[]>(() => {
  const merged = new Map<string, TeamIssue>()
  results.value.forEach(r => merged.set(String(r.id), r))
  const sel = selectedId.value ? known.get(selectedId.value) : null
  if (sel && !merged.has(String(sel.id))) merged.set(String(sel.id), sel)
  return [...merged.values()]
})

function optionLabel(i: TeamIssue) {
  return `#${i.identifier} ${i.title}`
}

function onUpdate(v: unknown) {
  const next = v === undefined || v === '' || v === null ? null : String(v)
  emit('update:modelValue', next)
  emit('change', next, next ? known.get(next) ?? null : null)
}
</script>

<template>
  <el-select
    :model-value="selectedId"
    filterable
    remote
    clearable
    :remote-method="remoteMethod"
    :loading="loading"
    :placeholder="placeholder"
    :disabled="disabled || !projectId"
    :style="{ width }"
    class="issue-picker"
    @update:model-value="onUpdate"
    @visible-change="onVisible"
  >
    <el-option
      v-for="i in displayOptions"
      :key="String(i.id)"
      :value="String(i.id)"
      :label="optionLabel(i)"
    >
      <span class="ip-opt">
        <span class="ip-hash">#{{ i.identifier }}</span>
        <span class="ip-title" :title="i.title">{{ i.title }}</span>
        <span v-if="i.assigneeName" class="ip-assignee">{{ i.assigneeName }}</span>
        <el-tag size="small" :type="(STATUS_TAG[i.status] as 'success') ?? 'info'" effect="plain" class="ip-status">
          {{ STATUS_LABEL[i.status] ?? i.status }}
        </el-tag>
      </span>
    </el-option>
    <template #empty>
      <p class="ip-empty">{{ loading ? '搜索中…' : (projectId ? '没有匹配的 issue' : '请先选择团队项目') }}</p>
    </template>
  </el-select>
</template>

<style scoped>
.ip-opt {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.ip-hash {
  flex: none;
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.ip-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ip-assignee {
  flex: none;
  max-width: 90px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.ip-status {
  flex: none;
}

.ip-empty {
  margin: 0;
  padding: 12px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}
</style>
