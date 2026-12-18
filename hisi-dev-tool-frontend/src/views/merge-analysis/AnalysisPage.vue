<script setup lang="ts">
import { ref, computed, watch, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useMergeAnalysisSession } from '@/composables/useMergeAnalysisSession'
import { rerunMergeAnalysisNode, confirmMergeAnalysis } from '@/api/merge-analysis'
import { exportMergeAnalysisMd } from '@/api/merge-analysis'
import { downloadBlob } from '@/utils/download'
import { useAuthStore } from '@/stores/auth'
import type { ImpactResult, TestScopeResult, DiffResult } from '@/types/merge-analysis'
import { mergeReportHead } from './reportHead'
import { groupSuggestions, suggestionNote } from './suggestionGroups'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()

const projectPath = route.query.projectPath as string
const sourceBranch = route.query.sourceBranch as string
const targetBranch = route.query.targetBranch as string
const sid = route.query.sid as string | undefined

const { status, events, currentNode, start, rejoin, sessionId, queuePosition } = useMergeAnalysisSession()

const diffResult = ref<DiffResult | null>(null)
const impactResult = ref<ImpactResult | null>(null)
const testScopeResult = ref<TestScopeResult | null>(null)
/** 最近一条过程消息（节点执行期间推送的分批进度等），运行中显示在步骤条下面 */
const latestProgress = ref('')

const stepNodes = ['diff_extract', 'impact_analysis', 'test_scope']

const activeStep = computed(() => {
  if (status.value === 'completed') return 3
  const idx = stepNodes.indexOf(currentNode.value)
  return idx >= 0 ? idx : 0
})

const crossServiceEntryCount = computed(() => impactResult.value?.crossServiceEntryCount ?? 0)

/** 报告开头的结论行：合并冲突 / 数据新鲜度 / 将被移除的接口（旧会话没有这些字段时为空，整块不显示） */
const reportHead = computed(() => mergeReportHead(impactResult.value, diffResult.value))

/** 回归建议：模型按主题归并成功时分组显示；否则是不带主题名的一组平铺清单。上面那行说明写明归并的结果或没做成的原因 */
const suggestionGroups = computed(() => groupSuggestions(testScopeResult.value))
const suggestionSummary = computed(() => suggestionNote(testScopeResult.value))

/** 测试范围的覆盖对账：没对上（只在旧会话/模型不可用时发生）用警告色提示 */
const scopeCoverage = computed(() => {
  const scope = testScopeResult.value
  if (!scope || scope.totalEntryCount === undefined) return null
  const total = scope.totalEntryCount
  const covered = scope.coveredEntryCount ?? 0
  const parts = [`受影响入口 ${total} 个，测试范围覆盖 ${covered} 个`]
  if (scope.batchCount) parts.push(`分 ${scope.batchCount} 批生成`)
  if (scope.crossServiceEntryCount) parts.push(`其中 ${scope.crossServiceEntryCount} 个来自别的微服务`)
  if (scope.degradedEntryCount) parts.push(`${scope.degradedEntryCount} 个入口模型未覆盖，已按冒烟用例兜底`)
  return { text: parts.join('，'), complete: covered >= total }
})

function riskColor(level: string): string {
  switch (level) {
    case 'HIGH': return 'danger'
    case 'MEDIUM': return 'warning'
    case 'LOW': return 'success'
    default: return 'info'
  }
}

// Track processed events to avoid re-parsing
let processedSeq = 0

watch(events, (evts) => {
  for (const ev of evts) {
    // 接口回来的 seq 是字符串（后端 long 序列化给 JS）：先转数值再比较，否则 "10" <= "9" 按字典序成立，第 10 条之后的事件全被跳过
    const seq = Number(ev.seq)
    if (seq <= processedSeq) continue
    processedSeq = seq

    // Handle NODES_CLEARED: reset downstream results
    if (ev.type === 'NODES_CLEARED') {
      const clearedNodes = ev.payload['clearedNodes']
      if (Array.isArray(clearedNodes)) {
        for (const nodeName of clearedNodes) {
          if (nodeName === 'diff_extract') diffResult.value = null
          if (nodeName === 'impact_analysis') impactResult.value = null
          if (nodeName === 'test_scope') testScopeResult.value = null
        }
      }
      continue
    }

    if (ev.type === 'NODE_DELTA') {
      const message = ev.payload['message']
      if (typeof message === 'string' && message) latestProgress.value = message
      continue
    }

    if (ev.type !== 'CHECKPOINT') continue
    const payload = ev.payload
    // DagExecutor format: nodeName + output; legacy format: node + data
    const node = (payload['nodeName'] ?? payload['node']) as string
    const output = payload['output']
    const dataStr = payload['data'] as string | undefined
    if (!node) continue

    let data: unknown = output
    if (!data && dataStr) {
      try { data = JSON.parse(dataStr) } catch { continue }
    }
    if (!data) continue

    // DagExecutor stores the merged accumulator map in `output`,
    // so each result is nested under its own key (diffResult, impactResult, etc.)
    const outMap = data as Record<string, unknown>

    switch (node) {
      case 'diff_extract':
        diffResult.value = (outMap.diffResult ?? data) as DiffResult
        break
      case 'impact_analysis':
        impactResult.value = (outMap.impactResult ?? data) as ImpactResult
        break
      case 'test_scope':
        testScopeResult.value = (outMap.testScopeResult ?? data) as TestScopeResult
        break
    }
  }
}, { deep: true })

async function handleRerun(nodeName: string): Promise<void> {
  if (!sid) return
  try {
    const resp = await rerunMergeAnalysisNode(sid, nodeName)
    const nextSeq = typeof resp['nextSeq'] === 'number' ? resp['nextSeq'] as number : 0
    processedSeq = nextSeq

    // Clear downstream results immediately
    const nodeIdx = stepNodes.indexOf(nodeName)
    latestProgress.value = ''
    for (let i = nodeIdx; i < stepNodes.length; i++) {
      if (stepNodes[i] === 'diff_extract') diffResult.value = null
      if (stepNodes[i] === 'impact_analysis') impactResult.value = null
      if (stepNodes[i] === 'test_scope') testScopeResult.value = null
    }

    rejoin(sid, nextSeq)
    ElMessage.success(`重新执行 ${nodeName}`)
  } catch {
    ElMessage.error('重新执行失败')
  }
}

// ──────────────── 结论确认门 ────────────────
const confirming = ref(false)
const rejectFeedback = ref('')
const rejecting = ref(false)

async function handleConfirm(action: 'approve' | 'reject'): Promise<void> {
  if (!sid) return
  if (action === 'reject' && !rejectFeedback.value.trim()) {
    ElMessage.warning('驳回必须填写反馈')
    return
  }
  confirming.value = true
  try {
    const resp = await confirmMergeAnalysis(sid, action, action === 'reject' ? rejectFeedback.value.trim() : undefined)
    rejectFeedback.value = ''
    // 确认 → 会话 DONE；驳回 → 从影响面重跑。都以会话状态为准重连。
    await rejoin(sid, resp.nextSeq)
    ElMessage.success(action === 'approve' ? '结论已确认' : '已驳回，正在带着反馈重新分析')
  } catch (e) {
    const msg = e instanceof Error ? e.message : '操作失败'
    ElMessage.error(msg)
  } finally {
    confirming.value = false
  }
}

function handleBack() {
  // Diff 预览页仅管理员可进：成员回到合入分析列表
  router.push(authStore.isAdmin
    ? { name: 'MergeAnalysisDiff', query: { projectPath, sourceBranch, targetBranch } }
    : { name: 'MergeAnalysisSessions' })
}

const exportingMd = ref(false)

async function handleExportMd(): Promise<void> {
  if (!sid) {
    ElMessage.warning("无法导出：缺少会话ID")
    return
  }
  exportingMd.value = true
  try {
    const blob = await exportMergeAnalysisMd(sid)
    const timestamp = new Date().toISOString().slice(0, 19).replace(/[:-]/g, "")
    const filename = `merge-analysis-${sid.slice(0, 8)}-${timestamp}.md`
    downloadBlob(blob, filename)
    ElMessage.success("分析报告已导出")
  } catch (e) {
    const msg = e instanceof Error ? e.message : "导出失败"
    ElMessage.error(msg)
  } finally {
    exportingMd.value = false
  }
}

onMounted(async () => {
  // If sid is provided, rejoin an existing session (from history list)
  if (sid) {
    try {
      await rejoin(sid, 0)
    } catch {
      ElMessage.error('恢复会话失败')
    }
    return
  }
  // Otherwise start a new session (from DiffPreviewPage)
  if (!projectPath || !sourceBranch || !targetBranch) {
    ElMessage.error('缺少必要参数')
    router.push({ name: 'MergeAnalysisInput' })
    return
  }
  try {
    await start(projectPath, sourceBranch, targetBranch)
  } catch {
    ElMessage.error('启动分析失败')
  }
})
</script>

<template>
  <div class="analysis-page">
    <el-page-header @back="handleBack" style="margin-bottom: 20px">
      <template #content>
        <span>合入影响分析: {{ sourceBranch || '—' }} → {{ targetBranch || '—' }}</span>
        <el-tag v-if="sessionId" size="small" effect="plain" style="margin-left: 8px; font-family: monospace">
          #{{ sessionId.slice(0, 8) }}
        </el-tag>
      </template>
    </el-page-header>

    <div style="margin-bottom: 20px; display: flex; justify-content: flex-end">
      <el-button
        type="success"
        :loading="exportingMd"
        :disabled="!sid || status !== 'completed'"
        @click="handleExportMd"
      >
        导出 MD
      </el-button>
    </div>

    <!-- Progress Steps -->
    <el-steps :active="activeStep" finish-status="success" align-center style="margin-bottom: 30px">
      <el-step title="Diff 提取" description="分析代码变更" />
      <el-step title="影响分析" description="KG + LLM 影响评估" />
      <el-step title="测试范围" description="生成测试建议" />
    </el-steps>

    <div v-if="status === 'running'" class="running-hint">
      <el-icon class="is-loading" :size="20"><Loading /></el-icon>
      <span style="margin-left: 8px">
        <template v-if="queuePosition > 1">排队中（第 {{ queuePosition }} 位）</template>
        <template v-else>正在执行: {{ currentNode }}</template>
      </span>
      <span v-if="latestProgress" class="progress-text">{{ latestProgress }}</span>
    </div>

    <div v-if="status === 'error'" style="margin-bottom: 20px">
      <el-alert title="分析失败" type="error" show-icon :closable="false" />
    </div>

    <el-alert
      v-if="status === 'waiting_confirm'"
      title="结论等你确认"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 20px"
    >
      <p style="margin: 4px 0 10px">影响与测试范围已产出。确认后这份报告才算完成、才能导出；觉得漏了可以驳回，会带着你的意见从影响面重新分析。</p>
      <template v-if="rejecting">
        <el-input
          v-model="rejectFeedback"
          type="textarea"
          :rows="2"
          maxlength="500"
          show-word-limit
          placeholder="例如：漏了管理端的调用入口，把 AdminUserController 也算进来"
        />
        <div style="margin-top: 8px; display: flex; gap: 8px; justify-content: flex-end">
          <el-button size="small" @click="rejecting = false">取消</el-button>
          <el-button size="small" type="danger" :loading="confirming" @click="handleConfirm('reject')">确认驳回</el-button>
        </div>
      </template>
      <template v-else>
        <div style="margin-top: 8px; display: flex; gap: 8px">
          <el-button size="small" @click="rejecting = true">驳回并说明</el-button>
          <el-button size="small" type="primary" :loading="confirming" @click="handleConfirm('approve')">确认结论</el-button>
        </div>
      </template>
    </el-alert>

    <!-- 报告开头：合并冲突结论 / 数据新鲜度 / 将被移除的接口。都是后端算好的事实，不依赖模型 -->
    <el-card v-if="reportHead.length" class="head-card" shadow="never" data-testid="merge-report-head">
      <div v-for="row in reportHead" :key="row.key" class="head-row">
        <el-tag :type="row.tone" size="small" effect="dark" class="head-label">{{ row.label }}</el-tag>
        <div class="head-body">
          <span class="head-title">{{ row.title }}</span>
          <span v-if="row.note" class="head-note">{{ row.note }}</span>
          <ul v-if="row.items?.length" class="head-items">
            <li v-for="(item, i) in row.items" :key="i"><span class="mono">{{ item }}</span></li>
          </ul>
        </div>
      </div>
    </el-card>

    <!-- Results -->
    <el-row :gutter="20" v-if="impactResult || testScopeResult">
      <!-- Left: Impact -->
      <el-col :span="12">
        <el-card v-if="impactResult">
          <template #header>
            <div style="display: flex; justify-content: space-between; align-items: center">
              <h4 style="margin: 0">影响分析</h4>
              <div>
                <el-tag :type="riskColor(impactResult.riskLevel)" style="margin-right: 8px">
                  {{ impactResult.riskLevel }}
                </el-tag>
                <el-button
                 
                  v-if="status === 'completed' && sid"
                  size="small"
                  type="warning"
                  plain
                  @click="handleRerun('impact_analysis')"
                >重新执行</el-button>
              </div>
            </div>
          </template>

          <p class="impact-summary">{{ impactResult.businessImpactSummary }}</p>

          <div v-if="impactResult.affectedServices?.length" class="service-tags">
            <span class="service-label">涉及服务:</span>
            <el-tag
              v-for="svc in impactResult.affectedServices"
              :key="svc"
              size="small"
              :type="svc === impactResult.affectedServices[0] ? 'primary' : 'warning'"
              effect="plain"
            >{{ svc }}</el-tag>
            <el-tooltip
              v-if="crossServiceEntryCount"
              content="这些入口属于别的微服务，隔着 Feign / Dubbo / HTTP / MQ 调用了本次变更的代码"
              placement="top"
            >
              <span class="cross-note">{{ crossServiceEntryCount }} 个来自别的微服务</span>
            </el-tooltip>
          </div>

          <h5>受影响的入口点 ({{ impactResult.affectedEntryPoints.length }})</h5>
          <el-table
            :data="impactResult.affectedEntryPoints"
            size="small"
            max-height="300"
            stripe
          >
            <el-table-column prop="entryType" label="类型" width="110">
              <template #default="{ row }">
                <el-tag size="small">{{ row.entryType }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="服务" width="130">
              <template #default="{ row }">
                <el-tag v-if="row.crossService" size="small" type="warning" effect="light">{{ row.serviceName || '别的服务' }}</el-tag>
                <span v-else class="service-name">{{ row.serviceName || '—' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="方法" min-width="200">
              <template #default="{ row }">
                <span class="mono">{{ row.className }}.{{ row.methodName }}</span>
              </template>
            </el-table-column>
            <el-table-column label="URL" min-width="170">
              <template #default="{ row }">
                <span v-if="row.urlPattern" class="mono">{{ row.httpMethod ? row.httpMethod + ' ' : '' }}{{ row.urlPattern }}</span>
                <span v-else-if="row.entryKey" class="mono entry-key">{{ row.entryKey }}</span>
                <span v-else style="color: #999">—</span>
              </template>
            </el-table-column>
          </el-table>

          <template v-if="impactResult.affectedFrontendCallers?.length">
            <h5>受影响的前端调用点 ({{ impactResult.affectedFrontendCallers.length }})</h5>
            <el-table
              :data="impactResult.affectedFrontendCallers"
              size="small"
              max-height="220"
              stripe
            >
              <el-table-column label="URL" min-width="170">
                <template #default="{ row }">
                  <span class="mono">{{ row.url }}</span>
                </template>
              </el-table-column>
              <el-table-column label="页面 / 组件" min-width="120">
                <template #default="{ row }">
                  <span v-if="row.componentName">{{ row.componentName }}</span>
                  <span v-else style="color: #999">—</span>
                </template>
              </el-table-column>
              <el-table-column label="源文件" min-width="180">
                <template #default="{ row }">
                  <span class="mono">{{ row.sourceFile }}</span>
                </template>
              </el-table-column>
              <el-table-column label="置信度" width="110">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.confidence === 'EXACT' ? 'success' : row.confidence === 'INFERRED' ? 'primary' : 'warning'" effect="light">
                    {{ row.confidence }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
          </template>
        </el-card>
      </el-col>

      <!-- Right: Test Scope -->
      <el-col :span="12">
        <el-card v-if="testScopeResult">
          <template #header>
            <div style="display: flex; justify-content: space-between; align-items: center">
              <h4 style="margin: 0">测试范围建议</h4>
              <el-button
               
                v-if="status === 'completed' && sid"
                size="small"
                type="warning"
                plain
                @click="handleRerun('test_scope')"
              >重新执行</el-button>
            </div>
          </template>

          <el-alert
            v-if="scopeCoverage"
            :title="scopeCoverage.text"
            :type="scopeCoverage.complete ? 'success' : 'warning'"
            :closable="false"
            show-icon
            style="margin-bottom: 12px"
          />

          <div v-for="(group, gi) in testScopeResult.groups" :key="gi" class="test-group" :class="{ degraded: group.degraded }">
            <div class="group-header">
              <span class="mono group-title">
                {{ group.urlRoot || group.entryPointName }}
                <el-tag v-if="group.serviceName" size="small" :type="group.serviceName === impactResult?.affectedServices?.[0] ? 'primary' : 'warning'" effect="plain" style="margin-left: 6px">
                  {{ group.serviceName }}
                </el-tag>
                <el-tag v-if="group.degraded" size="small" type="info" effect="plain" style="margin-left: 4px">冒烟兜底</el-tag>
              </span>
              <div style="display: flex; align-items: center; gap: 6px">
                <el-tag v-if="group.coveredEntryCount" size="small" type="info">
                  {{ group.coveredEntryCount }} 个入口
                </el-tag>
                <el-tag :type="riskColor(group.riskLevel)" size="small">
                  {{ group.riskLevel }}
                </el-tag>
              </div>
            </div>
            <div v-if="group.coveredMethods" class="group-methods">覆盖方法: {{ group.coveredMethods }}</div>
            <div v-else-if="group.urlPattern" class="group-url">{{ group.urlPattern }}</div>
            <ul class="test-cases">
              <li v-for="(tc, i) in group.testCases" :key="i">
                <el-tag :type="riskColor(tc.riskLevel)" size="small" style="margin-right: 6px">
                  {{ tc.riskLevel }}
                </el-tag>
                {{ tc.description }}
                <span v-if="tc.reason" class="case-reason">— {{ tc.reason }}</span>
              </li>
            </ul>
          </div>

          <el-divider v-if="suggestionGroups.length" />
          <div v-if="suggestionGroups.length">
            <h5>
              回归建议
              <span class="suggestion-total">共 {{ testScopeResult.regressionSuggestions.length }} 条</span>
            </h5>
            <div v-if="suggestionSummary" class="suggestion-note" data-testid="merge-suggestion-note">{{ suggestionSummary }}</div>
            <div
              v-for="(g, gi) in suggestionGroups"
              :key="gi + '-' + g.topic"
              class="suggestion-group"
              :class="{ titled: !!g.topic }"
              data-testid="merge-suggestion-group"
            >
              <div v-if="g.topic" class="suggestion-topic">
                {{ g.topic }}
                <span class="suggestion-count">{{ g.suggestions.length }} 条</span>
              </div>
              <ul>
                <li v-for="(s, i) in g.suggestions" :key="i">{{ s }}</li>
              </ul>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script lang="ts">
import { Loading } from '@element-plus/icons-vue'
export default { components: { Loading } }
</script>

<style scoped>
.analysis-page {
  max-width: 1200px;
  margin: 20px auto;
}
.running-hint {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
  color: var(--el-color-primary);
}
.progress-text {
  margin-left: 12px;
  color: var(--el-text-color-regular);
  font-size: 13px;
}
.service-tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 12px;
}
.service-label {
  font-size: 13px;
  color: var(--el-text-color-regular);
  margin-right: 2px;
}
.cross-note {
  font-size: 12px;
  color: var(--color-warn);
  cursor: help;
}
.service-name {
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.entry-key {
  color: var(--el-text-color-secondary);
}
.group-title {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
}
.test-group.degraded {
  opacity: 0.85;
}
.impact-summary {
  background: var(--el-fill-color-light);
  padding: 12px;
  border-radius: 4px;
  margin-bottom: 16px;
  line-height: 1.6;
}
.head-card {
  margin-bottom: 20px;
}
.head-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}
.head-row + .head-row {
  margin-top: 10px;
}
.head-label {
  flex: none;
  justify-content: center;
  width: 118px;
}
.head-body {
  flex: 1;
  min-width: 0;
  line-height: 22px;
}
.head-title {
  font-weight: 600;
}
.head-note {
  margin-left: 8px;
  color: var(--el-text-color-regular);
}
.head-items {
  margin: 4px 0 0;
  padding-left: 18px;
  color: var(--el-text-color-regular);
}
.head-items li {
  line-height: 20px;
}
.mono {
  font-family: monospace;
  font-size: 12px;
}
.test-group {
  margin-bottom: 16px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--el-border-color);
}
.test-group:last-child {
  border-bottom: none;
}
.group-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 4px;
}
.group-url {
  font-family: monospace;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 8px;
}
.group-methods {
  font-family: monospace;
  font-size: 12px;
  color: var(--el-text-color-regular);
  margin-bottom: 8px;
  padding: 4px 8px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
}
.test-cases {
  margin: 0;
  padding-left: 20px;
}
.test-cases li {
  margin-bottom: 6px;
  line-height: 1.6;
}
.case-reason {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.suggestion-total {
  margin-left: 8px;
  font-weight: normal;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.suggestion-note {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 8px;
}
.suggestion-group.titled {
  padding: 8px 12px;
  margin-bottom: 8px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
}
.suggestion-topic {
  font-weight: 600;
  margin-bottom: 4px;
}
.suggestion-count {
  margin-left: 6px;
  font-weight: normal;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
