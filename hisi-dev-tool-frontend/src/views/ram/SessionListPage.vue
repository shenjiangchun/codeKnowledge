<script setup lang="ts">
/**
 * RAM SessionListPage — 需求分析大师历史会话列表.
 * Route: /ram
 */
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listRamSessions, type SessionSummary } from '@/api/ram'
import { formatEpoch } from '@/utils/formatEpoch'

const router = useRouter()

const sessions = ref<SessionSummary[]>([])
const loading = ref(false)

async function loadSessions(): Promise<void> {
  loading.value = true
  try {
    sessions.value = await listRamSessions(50, 'DEMAND')
  } catch (e) {
    const msg = e instanceof Error ? e.message : '加载历史会话失败'
    ElMessage.warning(msg)
  } finally {
    loading.value = false
  }
}

onMounted(loadSessions)

function gotoNew(): void {
  router.push({ name: 'RamInput' })
}

function gotoDraft(sid: string | null): void {
  if (!sid) return
  router.push({ name: 'RamDraft', params: { sid } })
}

function statusTagType(status: string | null): '' | 'success' | 'warning' | 'danger' | 'info' {
  switch (status) {
    case 'DONE': return 'success'
    case 'RUNNING': return 'warning'
    case 'WAITING_CLARIFY': return 'warning'
    case 'WAITING_HITL': return 'warning'
    case 'ABORTED': return 'info'
    case 'FAILED': return 'danger'
    default: return 'info'
  }
}

function statusLabel(status: string | null): string {
  switch (status) {
    case 'DONE': return '已完成'
    case 'RUNNING': return '运行中'
    case 'WAITING_CLARIFY': return '待澄清'
    case 'WAITING_HITL': return '待确认'
    case 'ABORTED': return '已中止'
    case 'FAILED': return '失败'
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
  <div class="ram-session-list">
    <header class="rs-pagehead">
      <div>
        <h1 class="rs-title">需求分析</h1>
        <p class="rs-sub">从需求描述到影响面、实现方案与验证的多智能体流水线</p>
      </div>
      <div class="rs-actions">
        <el-button v-write type="primary" size="small" @click="gotoNew">创建新分析</el-button>
      </div>
    </header>
    <!-- V3 分组页签：需求分析（本页）/ 项目现状（精准定位） -->
    <nav class="rs-tabs" aria-label="变更评估分组">
      <span class="rs-tab on" aria-current="page">需求分析</span>
      <router-link class="rs-tab" to="/ram/status">项目现状</router-link>
    </nav>
    <el-card>
      <template #header>
        <div class="card-header">
          <span>历史会话</span>
        </div>
      </template>

      <div v-if="loading" class="loading-hint">加载中...</div>

      <div v-else-if="sessions.length === 0" class="empty-hint">
        暂无历史会话，点击「创建新分析」开始
      </div>

      <div v-else class="session-cards">
        <div class="session-count">共 {{ sessions.length }} 条记录</div>
        <div
          v-for="s in sessions"
          :key="s.sessionId ?? s.createdAt"
          class="session-card"
          @click="gotoDraft(s.sessionId)"
        >
          <div class="card-main">
            <span class="card-intent">{{ truncate(s.intent) }}</span>
            <span v-if="s.projectPaths" class="card-paths">{{ truncate(s.projectPaths, 120) }}</span>
          </div>
          <div class="card-meta">
            <el-tag size="small" :type="statusTagType(s.status)">{{ statusLabel(s.status) }}</el-tag>
            <span class="card-time">{{ formatTime(s.updatedAt || s.createdAt) }}</span>
            <span v-if="s.sessionId" class="card-sid">#{{ s.sessionId.slice(0, 8) }}</span>
          </div>
        </div>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.ram-session-list {
  padding: 0;
}
/* V3 页头与分组页签 */
.rs-pagehead { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-bottom: 14px; }
.rs-title { font-family: var(--font-display); font-size: var(--fs-20); font-weight: 600; line-height: 1.3; margin: 0; }
.rs-sub { color: var(--el-text-color-secondary); font-size: var(--fs-14); margin: 2px 0 0; max-width: 65ch; }
.rs-actions { flex: none; }
.rs-tabs { display: flex; gap: 2px; border-bottom: 1px solid var(--el-border-color); margin-bottom: 14px; }
.rs-tab { display: inline-flex; align-items: center; height: 34px; padding: 0 12px; border: 0; border-bottom: 2px solid transparent; background: transparent; color: var(--el-text-color-secondary); font-size: var(--fs-14); font-weight: 500; letter-spacing: 0.02em; cursor: pointer; white-space: nowrap; margin-bottom: -1px; text-decoration: none; }
.rs-tab:hover { color: var(--el-text-color-primary); }
.rs-tab.on { color: var(--el-text-color-primary); border-bottom-color: var(--el-text-color-primary); }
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
.session-count {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 12px;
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
.card-sid {
  font-size: 12px;
  color: var(--el-text-color-placeholder);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
</style>