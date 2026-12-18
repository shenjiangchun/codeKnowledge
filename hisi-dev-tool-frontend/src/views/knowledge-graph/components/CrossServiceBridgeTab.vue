<template>
  <div class="cross-service-bridge-tab">
    <!-- 跨服务调用：机机接口出站调用 × 提供方入口的匹配结果（CALLS_REMOTE 弱依赖边） -->
    <el-card class="section-card">
      <template #header>
        <div class="table-header">
          <div>
            <span>跨服务调用 ({{ remoteEdges.length }})</span>
            <span class="section-hint">Feign / Dubbo / gRPC / RestTemplate / MQ 调到的别的微服务的方法；每天 0 点全局重算，项目建图后自动局部重连</span>
          </div>
          <el-button v-write size="small" plain :loading="relinking" @click="relinkNow">立即重算</el-button>
        </div>
      </template>

      <div v-if="remoteStatCards.length" class="conf-row">
        <div v-for="c in remoteStatCards" :key="c.label" class="conf-card">
          <div class="conf-num">{{ c.count }}</div>
          <div class="conf-label">
            <el-tag :type="confidenceTagType(c.confidence)" size="small">{{ c.confidence }}</el-tag>
            <span class="conf-proto">{{ c.protocol }}</span>
          </div>
        </div>
      </div>
      <el-table
        v-loading="remoteLoading"
        :data="remoteEdges"
        size="small"
        max-height="320"
        empty-text="暂无跨服务调用匹配结果"
      >
        <el-table-column label="调用方" min-width="220">
          <template #default="{ row }">
            <span class="method-name">{{ row.callerClassName }}.{{ row.callerMethodName }}</span>
          </template>
        </el-table-column>
        <el-table-column label="协议" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="getBridgeTagType(row.protocol)" size="small">{{ row.protocol }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="目标服务" width="150">
          <template #default="{ row }">
            <span>{{ row.targetService || dirName(row.calleeProject) || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="目标端点" min-width="260">
          <template #default="{ row }">
            <span v-if="row.confidence !== 'UNRESOLVED'" class="method-name">{{ row.calleeClassName }}.{{ row.calleeMethodName }}</span>
            <span v-else class="text-muted">未解析：{{ row.targetEndpoint || '目标服务未建图或没对上入口' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="置信度" width="100" align="center">
          <template #default="{ row }">
            <el-tooltip :content="row.evidence || ''" placement="top" :disabled="!row.evidence">
              <el-tag :type="confidenceTagType(row.confidence)" size="small" effect="plain">{{ row.confidence }}</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="行号" width="70" align="center" prop="callLine" />
      </el-table>
    </el-card>

    <!--
      桥接统计：项目内部的 CALLS 边里带 bridgeType 的那部分（Feign / HTTP / MQ / Mapper / JPA / AOP），
      和上面「跨服务调用」表（CALLS_REMOTE，打到别的微服务的出站调用）是两批不同的数据。
      以前两组数放在同一个页签里又不说明，容易被当成「统计写 0、下面却列着 70 行」。
    -->
    <el-card shadow="never" class="section-card stats-card">
      <template #header>
        <div class="table-header">
          <div>
            <span>项目内的桥接调用</span>
            <span class="section-hint">当前项目内部经由 Feign / HTTP / MQ / Mapper / JPA / AOP 的调用；和上面的跨服务调用不是同一批数据</span>
          </div>
        </div>
      </template>
      <el-row :gutter="16" class="stats-row">
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="总桥接数" :value="stats.totalBridges" />
          </el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="Feign 调用" :value="stats.feignCount" />
          </el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="HTTP 调用" :value="stats.httpCount" />
          </el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="MQ 消息" :value="stats.mqCount" />
          </el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="Mapper" :value="stats.mapperCount" />
          </el-card>
        </el-col>
        <el-col :span="4">
          <el-card shadow="hover">
            <el-statistic title="JPA" :value="stats.jpaCount" />
          </el-card>
        </el-col>
      </el-row>
      <el-alert v-if="statsMismatch" type="warning" :closable="false" show-icon :title="statsMismatch" />
    </el-card>

    <!-- External Service Calls -->
    <el-card v-if="externalServices.length > 0" class="section-card">
      <template #header>
        <span>外部服务调用分布</span>
      </template>
      <div class="tag-list">
        <el-tag
          v-for="svc in externalServices"
          :key="svc.name"
          type="primary"
          class="service-tag"
        >
          {{ svc.name }}
          <el-badge :value="svc.count" :max="999" class="tag-badge" />
        </el-tag>
      </div>
    </el-card>

    <!-- MQ Topics -->
    <el-card v-if="mqTopics.length > 0" class="section-card">
      <template #header>
        <span>MQ Topic 分布</span>
      </template>
      <div class="tag-list">
        <el-tag
          v-for="topic in mqTopics"
          :key="topic.name"
          type="warning"
          class="service-tag"
        >
          {{ topic.name }}
          <el-badge :value="topic.count" :max="999" class="tag-badge" />
        </el-tag>
      </div>
    </el-card>

    <!-- Bridge Relationships Table：和上面的桥接统计是同一个口径（按类型逐个取，再合并） -->
    <el-card class="section-card">
      <template #header>
        <div class="table-header">
          <span>桥接关系列表（{{ filteredBridges.length }} 行）</span>
          <el-select
            v-model="filterType"
            placeholder="按类型筛选"
            clearable
            style="width: 160px"
          >
            <el-option label="全部" value="" />
            <el-option label="Feign" value="FEIGN" />
            <el-option label="HTTP" value="HTTP" />
            <el-option label="MQ" value="MQ" />
            <el-option label="Mapper" value="MAPPER" />
            <el-option label="JPA" value="JPA" />
            <el-option label="AOP" value="ASPECT" />
          </el-select>
        </div>
      </template>

      <el-table
        v-loading="loading"
        :data="filteredBridges"
        stripe
        border
        max-height="500"
        empty-text="暂无桥接关系数据"
      >
        <el-table-column label="源方法" min-width="220">
          <template #default="{ row }">
            <span class="method-name">
              {{ row.sourceClassName }}.{{ row.sourceMethodName }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="目标方法" min-width="220">
          <template #default="{ row }">
            <span v-if="row.targetClassName" class="method-name">
              {{ row.targetClassName }}.{{ row.targetMethodName }}
            </span>
            <span v-else class="text-muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="桥接类型" width="120" align="center">
          <template #default="{ row }">
            <el-tag :type="getBridgeTagType(row.bridgeType)" size="small">
              {{ row.bridgeType }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="详情" min-width="200">
          <template #default="{ row }">
            <span v-if="row.targetService">
              服务: {{ row.targetService }}
            </span>
            <span v-if="row.targetEndpoint">
              {{ row.targetService ? ' | ' : '' }}端点: {{ row.targetEndpoint }}
            </span>
            <span v-if="row.topic">
              Topic: {{ row.topic }}
            </span>
            <span v-if="row.sqlId">
              SQL: {{ row.sqlId }}
            </span>
            <span v-if="!row.targetService && !row.targetEndpoint && !row.topic && !row.sqlId" class="text-muted">
              —
            </span>
          </template>
        </el-table-column>
        <el-table-column label="行号" width="80" align="center" prop="callLine" />
      </el-table>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { knowledgeGraphApi, type BridgeStats, type CrossServiceEdge } from '@/api/knowledgeGraph'
import { bridgeStatsMismatch, protocolConfidenceCards } from '../utils/crossServiceStats'

interface Props {
  projectPath: string
  projectPaths?: string[]
}

const props = defineProps<Props>()

// ── 跨服务弱依赖边（CALLS_REMOTE） ──

const remoteEdges = ref<CrossServiceEdge[]>([])
const remoteLoading = ref(false)
const relinking = ref(false)

/** 协议 × 置信度卡片：直接在下面表格用的那批边上数，和表格永远同一口径（P38） */
const remoteStatCards = computed(() =>
  protocolConfidenceCards(remoteEdges.value).map(s => ({ ...s, label: `${s.protocol}-${s.confidence}` })),
)

function confidenceTagType(confidence: string | undefined): 'success' | 'primary' | 'warning' | 'info' {
  switch (confidence) {
    case 'EXACT': return 'success'
    case 'INFERRED': return 'primary'
    case 'AMBIGUOUS': return 'warning'
    default: return 'info'
  }
}

function dirName(path: string | undefined): string {
  if (!path) return ''
  const p = path.replace(/\\/g, '/')
  return p.substring(p.lastIndexOf('/') + 1)
}

async function loadRemoteEdges(): Promise<void> {
  remoteLoading.value = true
  try {
    // 只取边明细：卡片从这批边里数出来（以前另调一个全局统计接口，不按项目过滤，和表格口径不一致）
    const edges = await knowledgeGraphApi.getCrossServiceEdges(props.projectPaths ?? [])
    remoteEdges.value = (edges ?? []) as unknown as CrossServiceEdge[]
  } catch (error) {
    console.error('[CrossServiceBridge] Failed to load cross-service edges:', error)
  } finally {
    remoteLoading.value = false
  }
}

async function relinkNow(): Promise<void> {
  relinking.value = true
  try {
    // 聚合项目范围：传在看项目,重算只发生在范围内(范围外目标落 UNRESOLVED)
    const r = (await knowledgeGraphApi.relinkCrossService(props.projectPaths ?? [])) as unknown as Record<string, unknown>
    const byConf = (r.byConfidence ?? {}) as Record<string, number>
    ElMessage.success(
      `重算完成：匹配 ${String(r.matched ?? 0)} 条，未解析 ${String(r.unresolved ?? 0)} 条` +
        (Object.keys(byConf).length ? `（${Object.entries(byConf).map(([k, v]) => `${k} ${v}`).join('，')}）` : ''),
    )
    await loadRemoteEdges()
  } catch (error) {
    console.error('[CrossServiceBridge] relink failed:', error)
    ElMessage.error(error instanceof Error && error.message ? error.message : '重算失败')
  } finally {
    relinking.value = false
  }
}

interface BridgeRow {
  sourceClassName: string
  sourceMethodName: string
  targetClassName?: string
  targetMethodName?: string
  bridgeType: string
  targetService?: string
  targetEndpoint?: string
  topic?: string
  sqlId?: string
  callLine?: number
}

interface NameCount {
  name: string
  count: number
}

const loading = ref(false)
const filterType = ref('')

const stats = ref<BridgeStats>({
  mapperCount: 0,
  jpaCount: 0,
  mqCount: 0,
  feignCount: 0,
  httpCount: 0,
  aspectCount: 0,
  totalBridges: 0
})

const bridges = ref<BridgeRow[]>([])
const externalServices = ref<NameCount[]>([])
const mqTopics = ref<NameCount[]>([])

const filteredBridges = computed(() => {
  if (!filterType.value) return bridges.value
  return bridges.value.filter(b => b.bridgeType === filterType.value)
})

/** 统计卡片和桥接列表按理总是相等（后端同一个查询条件）；不相等就提示一句，不让人猜哪个是真的（加载途中不提示） */
const statsMismatch = computed(() => (loading.value ? '' : bridgeStatsMismatch(stats.value, bridges.value.length)))

function getBridgeTagType(type: string): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  const map: Record<string, 'primary' | 'success' | 'warning' | 'danger' | 'info'> = {
    FEIGN: 'primary',
    HTTP: 'success',
    MQ: 'warning',
    MAPPER: 'info',
    JPA: 'info',
    ASPECT: 'danger'
  }
  return map[type] ?? 'info'
}

async function loadBridgeStats(): Promise<void> {
  if (!props.projectPath) return

  loading.value = true
  try {
    const res = await knowledgeGraphApi.getBridgeStats(
      props.projectPaths ?? []
    )
    const data = res as unknown as Record<string, unknown>

    stats.value = {
      totalBridges: (data.totalBridges as number) ?? 0,
      mapperCount: (data.mapperCallCount as number) ?? (data.mapperCount as number) ?? 0,
      jpaCount: (data.jpaCallCount as number) ?? (data.jpaCount as number) ?? 0,
      mqCount: (data.mqCallCount as number) ?? (data.mqCount as number) ?? 0,
      feignCount: (data.feignCallCount as number) ?? (data.feignCount as number) ?? 0,
      httpCount: (data.httpCallCount as number) ?? (data.httpCount as number) ?? 0,
      aspectCount: (data.aspectCallCount as number) ?? (data.aspectCount as number) ?? 0
    }

    // Parse external service calls
    const svcMap = (data.externalServiceCalls as Record<string, number>) ?? {}
    externalServices.value = Object.entries(svcMap).map(([name, count]) => ({ name, count }))

    // Parse MQ topics
    const topicMap = (data.mqTopicCalls as Record<string, number>) ?? {}
    mqTopics.value = Object.entries(topicMap).map(([name, count]) => ({ name, count }))

    // Parse bridge list from feign/mq data embedded in stats, or load separately
    await loadBridgeList()
  } catch (error: unknown) {
    console.error('[CrossServiceBridge] Failed to load bridge stats:', error)
    ElMessage.error('加载桥接统计失败')
  } finally {
    loading.value = false
  }
}

async function loadBridgeList(): Promise<void> {
  const rows: BridgeRow[] = []
  const bridgeTypes = ['FEIGN', 'HTTP', 'MQ', 'MAPPER', 'JPA', 'ASPECT']

  const promises = bridgeTypes.map(async (type) => {
    try {
      const data = await knowledgeGraphApi.getBridgesByType(
        type,
        props.projectPaths ?? []
      ) as unknown as Array<{
        callerClassName: string
        callerMethodName: string
        calleeClassName: string
        calleeMethodName: string
        bridgeType: string
        callLine: number | null
        targetService: string | null
        targetEndpoint: string | null
        sqlId: string | null
      }>

      for (const item of data ?? []) {
        rows.push({
          sourceClassName: item.callerClassName ?? '',
          sourceMethodName: item.callerMethodName ?? '',
          targetClassName: item.calleeClassName ?? '',
          targetMethodName: item.calleeMethodName ?? '',
          bridgeType: item.bridgeType ?? type,
          targetService: item.targetService ?? undefined,
          targetEndpoint: item.targetEndpoint ?? undefined,
          sqlId: item.sqlId ?? undefined,
          callLine: item.callLine ?? undefined
        })
      }
    } catch {
      // This bridge type may not have data
    }
  })

  await Promise.all(promises)
  bridges.value = rows
}

watch(
  () => [props.projectPath, props.projectPaths],
  () => {
    loadBridgeStats()
    loadRemoteEdges()
  },
  { deep: true }
)

onMounted(() => {
  loadBridgeStats()
  loadRemoteEdges()
})
</script>

<style scoped>
.section-hint {
  margin-left: 10px;
  font-size: 12px;
  font-weight: 400;
  color: var(--el-text-color-secondary);
}

.conf-row {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 12px;
}

.conf-card {
  min-width: 110px;
  padding: 8px 12px;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  background: var(--color-rail);
}

.conf-num {
  font-size: 22px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.conf-label {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 2px;
}

.conf-proto {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.cross-service-bridge-tab {
  padding: 8px 0;
}

.stats-row {
  margin-bottom: 12px;
}

.stats-card :deep(.el-card__body) {
  padding-top: 12px;
}

.stats-row :deep(.el-card) {
  border-radius: 10px;
  border: 1px solid var(--el-border-color);
}

.stats-row :deep(.el-statistic__head) {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.stats-row :deep(.el-statistic__content) {
  font-size: 22px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.section-card {
  margin-bottom: 16px;
  border-radius: 10px;
}

.section-card :deep(.el-card__header) {
  font-weight: 600;
  font-size: 14px;
  color: var(--el-text-color-primary);
  background: var(--color-rail);
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.tag-list {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.service-tag {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border-radius: 8px;
  padding: 6px 12px;
  font-size: 13px;
}

.tag-badge {
  margin-left: 4px;
}

.table-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.method-name {
  font-family: 'JetBrains Mono', 'Fira Code', monospace;
  font-size: 12px;
  color: #5b8ff9;
}

.text-muted {
  color: var(--el-text-color-placeholder);
}
</style>
