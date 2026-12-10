<template>
  <div class="inbox">
    <div class="page-header">
      <h2>收件箱</h2>
      <el-button size="small" @click="handleMarkAllRead" :disabled="unread === 0">全部已读</el-button>
    </div>

    <el-empty v-if="!items.length && !loading" description="没有通知" />
    <div v-for="item in items" :key="String(item.id)" class="inbox-item" :class="{ unread: !item.readAt }" @click="openItem(item)">
      <el-tag :type="typeTag(item.type)" size="small">{{ typeLabel(item.type) }}</el-tag>
      <span class="inbox-body">{{ item.body }}</span>
      <span class="muted">{{ formatTime(item.createdAt) }}</span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { inboxApi, type InboxItem } from '@/api/inbox'

const router = useRouter()
const items = ref<InboxItem[]>([])
const unread = ref(0)
const loading = ref(false)

const typeMeta: Record<string, { label: string; tag: 'danger' | 'warning' | 'info' | 'success' }> = {
  DECISION_PENDING: { label: '待我决策', tag: 'warning' },
  ASSIGNED: { label: '指派给我', tag: 'info' },
  RUN_FAILED: { label: '运行失败', tag: 'danger' },
  MR_PENDING: { label: 'MR 待评审', tag: 'success' },
  MENTION: { label: '@提及', tag: 'info' },
}

function typeLabel(type: string) {
  return typeMeta[type]?.label ?? type
}

function typeTag(type: string): 'danger' | 'warning' | 'info' | 'success' {
  return typeMeta[type]?.tag ?? 'info'
}

async function load() {
  loading.value = true
  try {
    items.value = await inboxApi.list()
    unread.value = items.value.filter(i => !i.readAt).length
  } catch {
    ElMessage.error('加载收件箱失败')
  } finally {
    loading.value = false
  }
}

async function openItem(item: InboxItem) {
  if (!item.readAt) {
    try {
      await inboxApi.markRead(item.id)
      item.readAt = Date.now() / 1000
      unread.value = Math.max(0, unread.value - 1)
    } catch {
      /* 已读失败不阻塞跳转 */
    }
  }
  if (item.issueId) {
    router.push(`/team/issues`)
  }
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
  return new Date(Number(ts) * 1000).toLocaleString()
}

onMounted(load)
</script>

<style scoped>
.inbox {
  padding: 20px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 20px;
}

.page-header h2 {
  margin: 0;
  font-size: 18px;
}

.inbox-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  margin-bottom: 8px;
  cursor: pointer;
}

.inbox-item.unread {
  background: var(--el-color-primary-light-9, #ecf5ff);
}

.inbox-body {
  flex: 1;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
