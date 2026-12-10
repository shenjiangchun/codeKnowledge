<!-- DEPRECATED: 由 RamChatView.vue 替代 (多轮对话样式) -->
<script setup lang="ts">
/**
 * Phase2Page — V2 multi-agent orchestration report display.
 *
 * DEPRECATED: 由 RamChatView.vue (路径: /ram/chat) 替代。
 *
 * Pure REST polling pattern (V2 has its own status/report endpoints):
 * 1. Load report from V2 REST API (authoritative source)
 * 2. If still running, poll V2 status endpoint every 3s until terminal
 * 3. Render SummaryLayer + DetailLayer structured report
 */
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Loading } from '@element-plus/icons-vue'
import { getPhase2V2Report, getPhase2V2Status } from '@/api/ram'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()

const sid = computed<string>(() => String(route.params.sid ?? ''))

interface KeyFinding {
  id: string
  type: 'CRITICAL' | 'WARNING' | 'INFO'
  description: string
  chains?: string[]
}
interface CrossChainImpact {
  fromChain: string
  toChain: string
  relation: string
  description: string
}
interface ChainDetail {
  chainId: string
  chainName?: string
  summary?: string
  expandable?: boolean
}
interface Phase2Report {
  status?: string
  summaryLayer?: {
    domainOverview?: string
    overallFlowDiagramSvg?: string
    keyFindings?: KeyFinding[]
    crossChainImpacts?: CrossChainImpact[]
    overallRecommendations?: string[]
  }
  detailLayer?: {
    chains?: ChainDetail[]
    chainCount?: number
    totalMethodsAnalyzed?: number
    totalCodeSnippets?: number
  }
}

const report = ref<Phase2Report | null>(null)
const loading = ref<boolean>(true)
const error = ref<string | null>(null)
const pollTimer = ref<number | null>(null)

// V2 report status: DONE / FAILED / RUNNING / PENDING
const status = computed(() => {
  if (report.value?.status) {
    return report.value.status as string
  }
  return 'RUNNING'
})

const isRunning = computed(() => loading.value || status.value === 'RUNNING')
const isPending = computed(() => status.value === 'PENDING')
const isSuccess = computed(() => status.value === 'DONE')
const isFailed = computed(() => status.value === 'FAILED')

// ── V2 SummaryLayer computed ──
const domainOverview = computed(() => {
  const val = report.value?.summaryLayer?.domainOverview
  return typeof val === 'string' ? val : null
})

const overallFlowDiagramSvg = computed(() => {
  const val = report.value?.summaryLayer?.overallFlowDiagramSvg
  return typeof val === 'string' ? val : null
})

const keyFindings = computed(() => {
  const val = report.value?.summaryLayer?.keyFindings
  return Array.isArray(val) ? val : []
})

const crossChainImpacts = computed(() => {
  const val = report.value?.summaryLayer?.crossChainImpacts
  return Array.isArray(val) ? val : []
})

const overallRecommendations = computed(() => {
  const val = report.value?.summaryLayer?.overallRecommendations
  return Array.isArray(val) ? val : []
})

// ── V2 DetailLayer computed ──
const chains = computed(() => {
  const val = report.value?.detailLayer?.chains
  return Array.isArray(val) ? val : []
})

const chainCount = computed(() => report.value?.detailLayer?.chainCount ?? 0)
const totalMethodsAnalyzed = computed(() => report.value?.detailLayer?.totalMethodsAnalyzed ?? 0)
const totalCodeSnippets = computed(() => report.value?.detailLayer?.totalCodeSnippets ?? 0)

/** Poll V2 status + report until terminal */
async function pollV2(): Promise<void> {
  if (!sid.value) return
  try {
    // Fetch report (includes status field)
    const resp = await getPhase2V2Report(sid.value)
    if (resp.summaryLayer || resp.detailLayer) {
      report.value = resp as unknown as Phase2Report
    }

    if (resp.status === 'DONE' || resp.status === 'FAILED' || resp.status === 'PENDING') {
      stopPolling()
      loading.value = false
    }

    if (resp.status === 'FAILED') {
      error.value = '精确分析执行失败'
      ElMessage.error('精确分析失败，请查看错误信息')
    }

    if (resp.status === 'PENDING') {
      // 拆分完成，等待后续分析执行
    }
  } catch (e) {
    // If report not yet available, try status endpoint
    try {
      const st = await getPhase2V2Status(sid.value)
      if (st.status === 'FAILED') {
        stopPolling()
        loading.value = false
        error.value = '精确分析执行失败'
        ElMessage.error('精确分析失败，请查看错误信息')
      }
      // else: still RUNNING, keep polling
    } catch {
      const msg = e instanceof Error ? e.message : '获取报告失败'
      error.value = msg
      ElMessage.error(msg)
      stopPolling()
      loading.value = false
    }
  }
}

function startPolling(): void {
  pollV2()
  pollTimer.value = window.setInterval(pollV2, 3000)
}

function stopPolling(): void {
  if (pollTimer.value != null) {
    window.clearInterval(pollTimer.value)
    pollTimer.value = null
  }
}

async function initSession(id: string): Promise<void> {
  if (!id) {
    ElMessage.error('缺少 session id')
    router.replace({ name: 'RamInput' })
    return
  }

  loading.value = true
  error.value = null
  report.value = null

  // Step 1: Try to load report immediately
  try {
    const resp = await getPhase2V2Report(id)
    if (resp.summaryLayer || resp.detailLayer) {
      report.value = resp as unknown as Phase2Report
    }
    if (resp.status === 'DONE' || resp.status === 'FAILED' || resp.status === 'PENDING') {
      loading.value = false
      if (resp.status === 'FAILED') {
        error.value = '精确分析执行失败'
      }
      return
    }
  } catch {
    // Report not ready yet, continue to polling
  }

  // Step 2: Still running — start polling
  startPolling()
}

// Watch sid for route param changes
watch(sid, async (newSid, oldSid) => {
  if (newSid && newSid !== oldSid) {
    stopPolling()
    await initSession(newSid)
  }
})

onMounted(async () => {
  await initSession(sid.value)
})

onBeforeUnmount(() => {
  stopPolling()
})

function goBack(): void {
  // 「新建需求分析」页仅管理员可进：成员回到项目现状的会话列表
  router.push({ name: authStore.isAdmin ? 'RamInput' : 'StatusSessions' })
}
</script>

<template>
  <div class="phase2-page">
    <el-card>
      <template #header>
        <div class="card-header">
          <span>Phase2 V2 多Agent协作分析报告</span>
          <div class="header-actions">
            <el-tag :type="isSuccess ? 'success' : isFailed ? 'danger' : isPending ? 'warning' : 'warning'">
              {{ isSuccess ? '已完成' : isFailed ? '失败' : isPending ? '拆分完成' : '运行中' }}
            </el-tag>
            <el-button size="small" @click="goBack">返回</el-button>
          </div>
        </div>
      </template>

      <!-- Running: loading animation -->
      <div v-if="isRunning" class="loading-container">
        <el-icon class="is-loading" :size="32">
          <Loading />
        </el-icon>
        <span class="loading-text">正在执行V2多Agent协作分析（预计耗时2-5分钟）...</span>
        <span class="loading-hint">ChainSplitter 拆分链路 → ChainAnalysisAgent 并行分析 → ResultMerger 合并报告</span>
      </div>

      <!-- Failed: error message -->
      <div v-else-if="isFailed" class="error-container">
        <el-result icon="error" title="分析失败" :sub-title="error || '请检查日志查看详情'">
          <template #extra>
            <el-button type="primary" @click="goBack">返回重试</el-button>
          </template>
        </el-result>
      </div>

      <!-- Success: show report -->
      <div v-else-if="report && isSuccess" class="report-container">
        <!-- V2 分层报告 -->

        <!-- SummaryLayer: 领域概览 -->
        <el-card shadow="never" class="layer-card">
          <template #header>
            <span class="layer-title">第一层：领域概览</span>
          </template>

          <!-- 领域概览描述 -->
          <div v-if="domainOverview" class="section-content overview-text">
            {{ domainOverview }}
          </div>
          <div v-else class="empty-hint">暂无领域概览</div>

          <!-- 整体流程图 -->
          <div v-if="overallFlowDiagramSvg" class="svg-section" v-html="overallFlowDiagramSvg"></div>

          <!-- 关键发现 -->
          <div v-if="keyFindings.length > 0" class="findings-section">
            <h4>关键发现</h4>
            <div v-for="finding in keyFindings" :key="finding.id" class="finding-item">
              <el-tag size="small" :type="finding.type === 'CRITICAL' ? 'danger' : finding.type === 'WARNING' ? 'warning' : 'info'">
                {{ finding.type }}
              </el-tag>
              <span class="finding-desc">{{ finding.description }}</span>
              <div v-if="finding.chains?.length" class="finding-chains">
                <el-tag v-for="c in finding.chains" :key="c" size="small" type="info" class="chain-tag">{{ c }}</el-tag>
              </div>
            </div>
          </div>

          <!-- 跨链路影响 -->
          <div v-if="crossChainImpacts.length > 0" class="impacts-section">
            <h4>跨链路影响分析</h4>
            <div v-for="(impact, idx) in crossChainImpacts" :key="idx" class="impact-item">
              <span class="impact-from">{{ impact.fromChain }}</span>
              <el-icon><span>→</span></el-icon>
              <span class="impact-to">{{ impact.toChain }}</span>
              <el-tag size="small" type="warning">{{ impact.relation }}</el-tag>
              <span class="impact-desc">{{ impact.description }}</span>
            </div>
          </div>

          <!-- 整体建议 -->
          <div v-if="overallRecommendations.length > 0" class="recommendations-section">
            <h4>整体建议</h4>
            <ol>
              <li v-for="(rec, idx) in overallRecommendations" :key="idx">{{ rec }}</li>
            </ol>
          </div>
        </el-card>

        <!-- DetailLayer: 链路详情 -->
        <el-card shadow="never" class="layer-card" style="margin-top: 16px;">
          <template #header>
            <div class="detail-header">
              <span class="layer-title">第二层：链路详情</span>
              <div class="detail-stats">
                <el-tag type="info" size="small">链路: {{ chainCount }}</el-tag>
                <el-tag type="info" size="small">方法: {{ totalMethodsAnalyzed }}</el-tag>
                <el-tag type="info" size="small">代码片段: {{ totalCodeSnippets }}</el-tag>
              </div>
            </div>
          </template>

          <div v-if="chains.length > 0">
            <el-collapse>
              <el-collapse-item
                v-for="chain in chains"
                :key="chain.chainId"
                :title="chain.chainName || chain.chainId"
                :name="chain.chainId"
              >
                <div class="chain-summary">{{ chain.summary || '暂无摘要' }}</div>
                <el-tag v-if="chain.expandable" size="small" type="success" class="expandable-tag">可展开详情</el-tag>
              </el-collapse-item>
            </el-collapse>
          </div>
          <div v-else class="empty-hint">暂无链路分析数据</div>
        </el-card>
      </div>

      <!-- Pending: chains split but analysis not executed -->
      <div v-else-if="isPending && report" class="report-container">
        <el-card shadow="never" class="layer-card">
          <template #header>
            <div class="detail-header">
              <span class="layer-title">链路拆分完成</span>
              <div class="detail-stats">
                <el-tag type="warning" size="small">已拆分 {{ chainCount }} 条链路，等待后续分析</el-tag>
              </div>
            </div>
          </template>

          <div v-if="chains.length > 0">
            <el-collapse>
              <el-collapse-item
                v-for="chain in chains"
                :key="chain.chainId"
                :title="chain.chainName || chain.chainId"
                :name="chain.chainId"
              >
                <div class="chain-summary">{{ chain.summary || '等待分析' }}</div>
              </el-collapse-item>
            </el-collapse>
          </div>
          <div v-else class="empty-hint">暂无链路数据</div>
        </el-card>
      </div>

      <!-- Empty -->
      <div v-else class="empty-container">
        <el-empty description="暂无报告数据">
          <el-button type="primary" @click="goBack">返回</el-button>
        </el-empty>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.phase2-page {
  padding: 16px;
}
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}
.loading-container {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 60px 0;
  gap: 12px;
}
.loading-text {
  color: var(--el-text-color-regular);
  font-size: 14px;
  font-weight: 500;
}
.loading-hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.error-container {
  padding: 20px;
}
.report-container {
  padding: 16px;
}
.section-content {
  padding: 12px;
  background: var(--el-fill-color-light);
  border-radius: 6px;
}
.empty-hint {
  color: var(--el-text-color-secondary);
  text-align: center;
  padding: 16px;
}
.empty-container {
  text-align: center;
  padding: 40px;
  color: var(--el-text-color-secondary);
}
/* V2 layered report styles */
.layer-card {
  margin-bottom: 0;
}
.layer-title {
  font-weight: 600;
  font-size: 16px;
  color: var(--el-text-color-primary);
}
.detail-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
}
.detail-stats {
  display: flex;
  gap: 8px;
}
.overview-text {
  white-space: pre-wrap;
  line-height: 1.8;
}
.svg-section {
  margin: 16px 0;
  text-align: center;
}
.svg-section :deep(svg) {
  max-width: 100%;
  height: auto;
}
.findings-section,
.impacts-section,
.recommendations-section {
  margin-top: 16px;
}
.findings-section h4,
.impacts-section h4,
.recommendations-section h4 {
  margin: 0 0 12px;
  font-size: 14px;
  color: var(--el-text-color-regular);
}
.finding-item {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
  padding: 8px 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.finding-desc {
  color: var(--el-text-color-primary);
}
.finding-chains {
  display: flex;
  gap: 4px;
  margin-left: auto;
}
.chain-tag {
  margin-left: 4px;
}
.impact-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
}
.impact-from,
.impact-to {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 13px;
  color: var(--el-color-primary);
}
.impact-desc {
  color: var(--el-text-color-regular);
}
.chain-summary {
  padding: 8px 0;
  color: var(--el-text-color-primary);
  line-height: 1.6;
}
.expandable-tag {
  margin-top: 8px;
}
</style>
