<template>
  <div class="debt-board">
    <div class="page-header">
      <h2>技术债看板</h2>
    </div>

    <!-- KPI 头（沿用现有概览口径） -->
    <div class="kpi-row">
      <div class="kpi-card">
        <div class="kpi-label">技术债余额</div>
        <div class="kpi-value">{{ kpi.open }}</div>
        <div class="kpi-sub">P0 {{ kpi.p0 }} · P1 {{ kpi.p1 }} · P2 {{ kpi.p2 }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">清零进度</div>
        <div class="kpi-value">{{ progress }}%</div>
        <div class="kpi-sub">已清零 {{ kpi.done }} / 共 {{ kpi.total }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">近 7 天清零</div>
        <div class="kpi-value">{{ kpi.cleared7d }}</div>
        <div class="kpi-sub">—</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">在途修复</div>
        <div class="kpi-value">{{ kpi.running }}</div>
        <div class="kpi-sub">修复中 + 方案确认中</div>
      </div>
    </div>

    <!-- 按项目分布 -->
    <el-table v-if="kpi.byProject?.length" :data="kpi.byProject" border size="small" class="project-dist">
      <el-table-column prop="name" label="项目" min-width="200" />
      <el-table-column prop="total" label="总数" width="90" />
      <el-table-column prop="open" label="未清零" width="90" />
      <el-table-column prop="done" label="已清零" width="90" />
    </el-table>

    <!-- 筛选 + 列表 -->
    <div class="filter-bar">
      <el-select v-model="filters.status" style="width: 130px" clearable placeholder="状态" @change="loadBoard">
        <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="filters.source" style="width: 130px" clearable placeholder="来源" @change="loadBoard">
        <el-option label="日志" value="log" />
        <el-option label="架构·规则" value="arch_rule" />
        <el-option label="架构·AI" value="arch_ai" />
      </el-select>
      <el-select v-model="filters.severity" style="width: 110px" clearable placeholder="严重度" @change="loadBoard">
        <el-option v-for="s in ['P0', 'P1', 'P2']" :key="s" :label="s" :value="s" />
      </el-select>
    </div>

    <el-table :data="debts" v-loading="loading" border stripe>
      <el-table-column prop="identifier" label="#" width="70" />
      <el-table-column prop="title" label="标题" min-width="200" show-overflow-tooltip />
      <el-table-column prop="evidenceSource" label="来源" width="110" />
      <el-table-column label="严重度" width="90">
        <template #default="{ row }">
          <el-tag :type="severityTagType(row.evidenceSeverity)" size="small">{{ row.evidenceSeverity ?? 'P2' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="evidenceRootCause" label="根因摘要" min-width="160" show-overflow-tooltip />
      <el-table-column label="操作" width="130">
        <template #default="{ row }">
          <el-button size="small" @click="goIssue(row)">去派发</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { debtApi, type DebtKpi } from '@/api/debt'
import type { TeamIssue } from '@/api/issue'

const router = useRouter()

const statuses = [
  { value: 'backlog', label: '待规划' },
  { value: 'todo', label: '待办' },
  { value: 'in_progress', label: '进行中' },
  { value: 'in_review', label: '评审中' },
  { value: 'done', label: '已完成' },
]

const kpi = ref<DebtKpi>({ total: 0, open: 0, running: 0, done: 0, cleared7d: 0, p0: 0, p1: 0, p2: 0, byProject: [] })
const debts = ref<TeamIssue[]>([])
const loading = ref(false)
const filters = reactive({ status: '', source: '', severity: '' })

const progress = computed(() => {
  const total = Number(kpi.value.total)
  if (!total) return 0
  return Math.round((Number(kpi.value.done) / total) * 100)
})

async function loadKpi() {
  try {
    kpi.value = await debtApi.kpi()
  } catch {
    ElMessage.error('加载 KPI 失败')
  }
}

async function loadBoard() {
  loading.value = true
  try {
    debts.value = await debtApi.board({
      status: filters.status || undefined,
      source: filters.source || undefined,
      severity: filters.severity || undefined
    })
  } catch {
    ElMessage.error('加载技术债列表失败')
  } finally {
    loading.value = false
  }
}

function goIssue(issue: TeamIssue) {
  router.push(`/team/issues?project=${issue.projectId}`)
}

function statusLabel(status: string) {
  return statuses.find(s => s.value === status)?.label ?? status
}

function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
    done: 'success', in_progress: 'primary', in_review: 'warning', backlog: 'info', todo: 'danger'
  }
  return map[status] ?? 'info'
}

function severityTagType(severity: string | null): 'danger' | 'warning' | 'info' {
  const map: Record<string, 'danger' | 'warning' | 'info'> = { P0: 'danger', P1: 'warning', P2: 'info' }
  return map[severity ?? 'P2'] ?? 'info'
}

onMounted(() => {
  loadKpi()
  loadBoard()
})
</script>

<style scoped>
.debt-board {
  padding: 20px;
}

.page-header {
  margin-bottom: 20px;
}

.page-header h2 {
  margin: 0;
  font-size: 18px;
}

.kpi-row {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
}

.kpi-card {
  flex: 1;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 14px 16px;
}

.kpi-label {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-bottom: 6px;
}

.kpi-value {
  font-size: 24px;
  font-weight: 600;
}

.kpi-sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-top: 4px;
}

.project-dist {
  margin-bottom: 16px;
}

.filter-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 16px;
}
</style>
