<template>
  <div class="inbox">
    <TeamPageHeader title="收件箱"
      description="指派给你、等你决策、运行失败、MR 待评审和 @提及都会通知到这里；点一条直达对应的 issue。">
      <el-button size="small" :disabled="unread === 0" @click="handleMarkAllRead">全部已读</el-button>
    </TeamPageHeader>

    <div class="quick-tabs" role="tablist" aria-label="通知类型">
      <button
        v-for="t in tabs"
        :key="t.key"
        type="button"
        class="quick-tab"
        role="tab"
        :aria-selected="filter === t.key"
        :class="{ on: filter === t.key }"
        @click="filter = t.key"
      >
        {{ t.label }}<span class="qt-n">{{ countOf(t.key) }}</span>
      </button>
    </div>

    <div v-if="filtered.length" class="inbox-list">
      <div v-for="item in filtered" :key="String(item.id)" class="inbox-item" :class="{ unread: !item.readAt }"
        :data-type="item.type" role="button" tabindex="0" @click="openItem(item)" @keyup.enter="openItem(item)">
        <span class="dot" aria-hidden="true"></span>
        <el-tag :type="typeTag(item.type)" size="small" effect="plain">{{ typeLabel(item.type) }}</el-tag>
        <span class="inbox-body">
          {{ bodyOf(item) }}
          <span v-if="item.identifier" class="issue-ref">#{{ item.identifier }}</span>
        </span>
        <span class="muted">{{ formatTime(item.createdAt) }}</span>
        <el-icon class="go" aria-hidden="true"><ArrowRight /></el-icon>
      </div>
    </div>

    <el-empty v-else-if="!loading" :image-size="90" :description="filter === 'all' ? '没有通知' : '这一类暂时没有通知'">
      <el-button v-if="filter !== 'all'" @click="filter = 'all'">看全部通知</el-button>
      <el-button v-else type="primary" plain @click="router.push('/team/issues')">去 Issues 看看</el-button>
    </el-empty>
  </div>
</template>

<script setup lang="ts">
import { computed, onActivated, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowRight } from '@element-plus/icons-vue'
import { inboxApi, type InboxItem } from '@/api/inbox'
import { useTeamStore } from '@/stores/team'
import { INBOX_TYPES, dedupeInboxItems, inboxBodyLead, inboxBodyWithName, inboxTarget } from '@/views/team/inboxItems'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

/**
 * 收件箱（v7.0 体验补全）：按类型筛选；点通知直达那条 issue（自动切到它所在的团队项目）。
 * - 同一条评论不显示成两行：后端已做 60 秒去重，这里再按「类型 + 对象 + 正文」兜一道底
 * - 正文开头的用户名换成姓名；没有填姓名的人原样显示用户名
 * - PROJECT_REQUEST（建项目申请）没有 issueId：跳到团队项目页的申请区
 */
const router = useRouter()
const teamStore = useTeamStore()
const names = usePeopleNames()

const tabs = computed(() => [
  { key: 'all', label: '全部' },
  ...Object.entries(INBOX_TYPES).map(([key, m]) => ({ key, label: m.label })),
])

const rawItems = ref<InboxItem[]>([])
const unread = ref(0)
const loading = ref(false)
const filter = ref<'all' | string>('all')

const items = computed(() => dedupeInboxItems(rawItems.value))
const filtered = computed(() => filter.value === 'all' ? items.value : items.value.filter(i => i.type === filter.value))

// 正文开头的用户名一次查齐姓名
watch(items, (list) => {
  names.ensure(list.map(i => inboxBodyLead(i.body)).filter(Boolean))
}, { immediate: true })

function bodyOf(item: InboxItem): string {
  return inboxBodyWithName(item.body, u => names.nameOf(u))
}

function countOf(key: string) {
  if (key === 'all') return items.value.filter(i => !i.readAt).length
  return items.value.filter(i => i.type === key && !i.readAt).length
}

function typeLabel(type: string) {
  return INBOX_TYPES[type]?.label ?? '通知'
}

function typeTag(type: string): 'danger' | 'warning' | 'info' | 'success' {
  return INBOX_TYPES[type]?.tag ?? 'info'
}

async function load() {
  loading.value = true
  try {
    rawItems.value = await inboxApi.list()
    unread.value = items.value.filter(i => !i.readAt).length
  } catch {
    ElMessage.error('加载收件箱失败')
  } finally {
    loading.value = false
  }
}

function markRead(item: InboxItem) {
  // 先跳转，已读在后台标：等接口回来再跳，点一下要顿一个往返
  if (!item.readAt) {
    item.readAt = Math.floor(Date.now() / 1000)
    unread.value = Math.max(0, unread.value - 1)
    inboxApi.markRead(item.id).catch(() => { /* 标已读失败不影响跳转 */ })
  }
}

function openItem(item: InboxItem) {
  const target = inboxTarget(item)
  if (!target) {
    ElMessage.info('这条通知没有可跳转的对象')
    return
  }
  markRead(item)
  if (item.issueId) {
    // 通知可能来自别的团队项目：先切过去，Issues 页落地后直接打开这条
    if (item.projectId && teamStore.projects.some(p => p.id === item.projectId)
      && item.projectId !== teamStore.currentId) {
      teamStore.setCurrent(String(item.projectId))
    }
    teamStore.requestOpenIssue(item.issueId)
  }
  router.push(target)
}

async function handleMarkAllRead() {
  try {
    await inboxApi.markAllRead()
    await load()
    ElMessage.success('已全部标记为已读')
  } catch {
    ElMessage.error('操作失败')
  }
}

function formatTime(ts: number | string) {
  if (!ts) return '-'
  const n = Number(ts)
  if (!Number.isFinite(n)) return '-'
  return new Date(n < 1e12 ? n * 1000 : n).toLocaleString()
}

// 回到这个页面（keep-alive）时刷新未读；项目清单拉一次，供跳转时判断通知所属项目是否可见
onMounted(() => {
  load()
  teamStore.load()
})
onActivated(load)
</script>

<style scoped>
.quick-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 12px;
  border-bottom: 1px solid var(--color-border);
}

.quick-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px 8px;
  border: 0;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: color var(--dur), border-color var(--dur);
}

.quick-tab:hover {
  color: var(--color-text-primary);
}

.quick-tab.on {
  color: var(--color-accent-hover);
  border-bottom-color: var(--color-accent);
  font-weight: 600;
}

.qt-n {
  min-width: 20px;
  padding: 0 6px;
  border-radius: 9px;
  background: var(--color-surface-2);
  font-size: var(--fs-12);
  line-height: 18px;
  text-align: center;
  color: var(--color-text-muted);
}

.quick-tab.on .qt-n {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.inbox-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px 12px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  margin-bottom: 8px;
  cursor: pointer;
  transition: border-color var(--dur), background-color var(--dur);
}

.inbox-item:hover,
.inbox-item:focus-visible {
  border-color: var(--color-accent);
  outline: none;
}

.inbox-item.unread {
  background: var(--el-color-primary-light-9, #ecf5ff);
}

.dot {
  flex: none;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: transparent;
}

.inbox-item.unread .dot {
  background: var(--color-accent);
}

.inbox-body {
  flex: 1;
  min-width: 0;
}

.issue-ref {
  margin-left: 6px;
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.go {
  flex: none;
  color: var(--color-icon);
  font-size: 12px;
}

.muted {
  flex: none;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
