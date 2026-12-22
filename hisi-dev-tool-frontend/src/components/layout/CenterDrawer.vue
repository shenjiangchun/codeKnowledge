<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { pendingItems, runningItems, type CenterItem } from '@/api/center'
import { useTeamStore } from '@/stores/team'

/**
 * 待确认中心 / 运行托盘抽屉（V3 inbox/tray）：数据来自聚合接口 /api/center。
 * kind=pending → 待确认中心；kind=running → 运行托盘（含排队）。
 */
const props = defineProps<{ modelValue: boolean; kind: 'pending' | 'running' }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const router = useRouter()
const teamStore = useTeamStore()
const items = ref<CenterItem[]>([])
const loading = ref(false)
const failed = ref(false)

const KIND_LABEL: Record<string, string> = {
  'fix-run': '修复运行',
  'ram-demand': '需求分析',
  'ram-demand-clarify': '需求澄清',
  'ram-demand-hitl': '需求确认',
  merge: '合入分析',
  phase2: '精准定位',
  'kg-task': '图谱构建',
  'vector-task': '向量生成',
  'log-report': '日志报告',
  'team-task': '智能体任务',
  gate: '修复方案',
  'tool-approval': '工具审批',
  plan: '计划审批',
}

/** 状态原文翻译（P4 轮：修复运行的 WAITING_CONFIRM 直接英文裸奔）。 */
const STATUS_LABEL: Record<string, string> = {
  WAITING_CONFIRM: '等待确认',
  WAITING_CLARIFY: '等待澄清',
  WAITING_HITL: '等待人工',
  RUNNING: '进行中',
  PENDING: '排队中',
  QUEUED: '排队中',
  DISPATCHED: '已派发',
  FAILED: '失败',
  DONE: '已完成',
  ABORTED: '已中止',
  INTERRUPTED: '已中断',
}

function statusLabel(item: CenterItem): string {
  return STATUS_LABEL[item.status] ?? item.status
}

const title = () => (props.kind === 'pending' ? '待确认中心' : '运行托盘')

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    loading.value = true
    failed.value = false
    try {
      items.value = props.kind === 'pending' ? await pendingItems() : await runningItems()
    } catch {
      failed.value = true
      items.value = []
    } finally {
      loading.value = false
    }
  },
)

function kindLabel(item: CenterItem): string {
  return KIND_LABEL[item.kind] ?? item.kind
}

function go(item: CenterItem) {
  // 人工门条目：落到 issue 详情（跨页打开走 store 请求，避免 ?issue= 参数给 keep-alive 多存一份实例）
  if (item.issueId) {
    emit('update:modelValue', false)
    teamStore.requestOpenIssue(item.issueId)
    router.push(item.url && item.url.startsWith('/') ? item.url : '/team/issues')
    return
  }
  if (item.url && item.url.startsWith('/')) {
    emit('update:modelValue', false)
    router.push(item.url)
  }
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :title="title()"
    size="min(440px, 100vw - 32px)"
    class="center-drawer"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div v-loading="loading" class="center-body">
      <template v-if="!loading && !failed">
        <button
          v-for="item in items"
          :key="`${item.kind}-${item.id}`"
          class="center-item"
          :class="{ linkable: item.url && item.url.startsWith('/') }"
          type="button"
          @click="go(item)"
        >
          <span class="center-kind tag">{{ kindLabel(item) }}</span>
          <span class="center-title">{{ item.title }}</span>
          <span class="center-status muted">{{ statusLabel(item) }}</span>
        </button>
        <div v-if="items.length === 0" class="center-empty">
          {{ kind === 'pending' ? '没有待确认的项' : '没有运行中的任务' }}
        </div>
      </template>
      <div v-else-if="failed" class="center-empty">加载失败，请稍后重试</div>
    </div>
  </el-drawer>
</template>

<style scoped>
.center-body {
  min-height: 120px;
}

.center-item {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 12px 4px;
  border: 0;
  border-bottom: 1px solid var(--color-border);
  background: transparent;
  font: inherit;
  text-align: left;
  cursor: default;
}

.center-item.linkable {
  cursor: pointer;
}

.center-item.linkable:hover {
  background: var(--color-surface-2);
}

.center-kind {
  flex: none;
}

.center-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.center-status {
  flex: none;
  font-size: var(--fs-12);
}

.center-empty {
  padding: 40px 0;
  text-align: center;
  color: var(--color-text-muted);
}

/* 复用 V3 tag 小芯片外观（局部实现，避免依赖全局类名） */
.tag {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 6px;
  border-radius: 4px;
  font-size: var(--fs-12);
  font-weight: 500;
  letter-spacing: 0.01em;
  white-space: nowrap;
  line-height: 1;
  background: var(--color-surface-2);
  color: var(--color-text-secondary);
}

.muted {
  color: var(--color-text-muted);
}
</style>
