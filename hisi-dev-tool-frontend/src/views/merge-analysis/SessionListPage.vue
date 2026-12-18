<script setup lang="ts">
/**
 * Merge Analysis SessionListPage — show history sessions + "New" entry point.
 * Route: /merge-analysis
 */
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listMergeAnalysisSessions, type MergeSessionSummary } from '@/api/merge-analysis'
import { analysisEmptyText } from '@/api/analysisAccess'
import { useAuthStore } from '@/stores/auth'
import { formatEpoch } from '@/utils/formatEpoch'

const router = useRouter()
const authStore = useAuthStore()
/** 空状态按身份区分（v7 试用 P37）：合入分析由管理员发起，成员看到的是「谁能创建」 */
const emptyText = computed(() => analysisEmptyText('merge', authStore.isAdmin))

const sessions = ref<MergeSessionSummary[]>([])
const loading = ref(false)

async function loadSessions(): Promise<void> {
  loading.value = true
  try {
    sessions.value = await listMergeAnalysisSessions(50)
  } catch (e) {
    const msg = e instanceof Error ? e.message : '加载历史会话失败'
    ElMessage.warning(msg)
  } finally {
    loading.value = false
  }
}

onMounted(loadSessions)

function gotoNew(): void {
  router.push({ name: 'MergeAnalysisInput' })
}

function gotoResult(sid: string | null): void {
  if (!sid) return
  router.push({
    name: 'MergeAnalysisResult',
    query: { sid }
  })
}

function statusTagType(status: string | null): '' | 'success' | 'warning' | 'danger' | 'info' {
  switch (status) {
    case 'DONE': return 'success'
    case 'RUNNING': return 'warning'
    case 'WAITING_CONFIRM': return 'warning'
    case 'FAILED': return 'danger'
    case 'ABORTED': return 'info'
    default: return 'info'
  }
}

function statusLabel(status: string | null): string {
  switch (status) {
    case 'DONE': return '已完成'
    case 'RUNNING': return '运行中'
    case 'WAITING_CONFIRM': return '待确认'
    case 'FAILED': return '失败'
    case 'ABORTED': return '已中止'
    default: return status ?? '—'
  }
}

function formatTime(ts: number | string | null): string {
  return formatEpoch(ts)
}

function truncate(s: string | null, max = 80): string {
  if (!s) return '—'
  return s.length > max ? s.slice(0, max) + '...' : s
}
</script>

<template>
  <div class="merge-session-list">
    <el-card>
      <template #header>
        <div class="card-header">
          <span>合入分析</span>
          <el-button type="primary" size="small" @click="gotoNew">
            新建分析
          </el-button>
        </div>
      </template>

      <div v-if="loading" class="loading-hint">加载中...</div>

      <div v-else-if="sessions.length === 0" class="empty-hint">
        {{ emptyText }}
      </div>

      <div v-else class="session-cards">
        <div
          v-for="s in sessions"
          :key="s.sessionId ?? s.createdAt"
          class="session-card"
          @click="gotoResult(s.sessionId)"
        >
          <div class="card-main">
            <span class="card-intent">{{ truncate(s.intent) }}</span>
            <span v-if="s.projectPaths" class="card-paths">{{ truncate(s.projectPaths, 120) }}</span>
          </div>
          <div class="card-meta">
            <el-tag size="small" :type="statusTagType(s.status)">{{ statusLabel(s.status) }}</el-tag>
            <span class="card-time">{{ formatTime(s.updatedAt || s.createdAt) }}</span>
          </div>
        </div>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.merge-session-list {
  padding: 16px;
}
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.loading-hint,
.empty-hint {
  text-align: center;
  padding: 40px 0;
  color: var(--el-text-color-secondary);
  font-size: 14px;
}
.session-cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.session-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  cursor: pointer;
  transition: border-color 0.2s, background 0.2s;
}
.session-card:hover {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.card-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.card-intent {
  font-weight: 500;
  color: var(--el-text-color-primary);
  font-size: 14px;
}
.card-paths {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.card-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  margin-left: 16px;
}
.card-time {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}
</style>
