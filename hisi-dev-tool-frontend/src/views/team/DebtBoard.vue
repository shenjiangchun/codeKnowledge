<template>
  <div class="debt-board">
    <TeamPageHeader title="技术债看板"
      description="日志和架构分析发现的技术债汇总：余额、清零进度、近 7 天清零。看中哪条就「去派发」成 issue，交给人或智能体处理。" />

    <!-- KPI 头（沿用现有概览口径） -->
    <div class="kpi-row">
      <div class="kpi-card">
        <div class="kpi-label">技术债余额</div>
        <div class="kpi-value">{{ kpi.open }}</div>
        <div class="kpi-sub">P0 {{ kpi.p0 }} · P1 {{ kpi.p1 }} · P2 {{ kpi.p2 }}（未清零，含进行中）</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">清零进度</div>
        <div class="kpi-value">{{ progress }}%</div>
        <div class="kpi-sub">已清零 {{ kpi.done }} / 共 {{ kpi.total }}（余额 + 已清零 = 共）</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">近 7 天清零</div>
        <div class="kpi-value">{{ kpi.cleared7d }}</div>
        <div class="kpi-sub">{{ Number(kpi.cleared7d) > 0 ? '团队在稳步推进' : '这周还没有清零记录' }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">在途修复</div>
        <div class="kpi-value">{{ kpi.running }}</div>
        <div class="kpi-sub">修复中 + 方案确认中 · 到「清零工作台」确认方案</div>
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

    <el-table :data="debts" v-loading="loading" border stripe max-height="600" class="debt-table">
      <el-table-column prop="identifier" label="#" width="70" />
      <el-table-column prop="title" label="标题" min-width="220" show-overflow-tooltip />
      <el-table-column label="项目" width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ projectName(row.projectId) }}</template>
      </el-table-column>
      <el-table-column label="来源" width="110">
        <template #default="{ row }">{{ sourceLabel(row.evidenceSource) }}</template>
      </el-table-column>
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
      <!-- P8 修复（2026-12-22）：根因摘要是整段 LLM 文本（证据锚点+因果链），以前整段塞进单元格行高失控、
           整页不可扫读（m2 体验轮）。现在单元格只放结论第一句，点「展开」看全文。 -->
      <el-table-column label="根因摘要" min-width="260">
        <template #default="{ row }">
          <div class="rootcause-cell">
            <span class="rootcause-first">{{ firstLine(row.evidenceRootCause) }}</span>
            <el-button
              v-if="hasMoreLines(row.evidenceRootCause)"
              link
              type="primary"
              size="small"
              @click="openRootCause(row)"
            >
              展开
            </el-button>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="130" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="goIssue(row)">去派发</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" :description="kpi.total ? '没有符合筛选条件的技术债' : '还没有技术债——到「项目洞察 → 架构诊断」或「问题诊断 → 日志分析」跑一次分析'" />
      </template>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { debtApi, type DebtKpi } from '@/api/debt'
import { teamApi } from '@/api/team'
import { useTeamStore } from '@/stores/team'
import type { TeamIssue } from '@/api/issue'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

/** P8（2026-12-22）：根因摘要单元格只放第一句，全文经弹窗看（LLM 长文本不再撑爆表格） */
function firstLine(text: string | null | undefined): string {
  const t = (text ?? '').trim()
  if (!t) return '—'
  const newline = t.search(/\r?\n/)
  return newline < 0 ? t : t.slice(0, newline)
}

function hasMoreLines(text: string | null | undefined): boolean {
  return ((text ?? '').match(/\r?\n/g) ?? []).length > 0
}

function openRootCause(row: { title?: string; evidenceRootCause?: string }): void {
  ElMessageBox.alert(row.evidenceRootCause ?? '', '根因摘要 · ' + (row.title ?? ''), {
    confirmButtonText: '关闭',
    customStyle: { maxWidth: '720px' },
  })
}

const router = useRouter()
const teamStore = useTeamStore()

/** 项目 id → 名称（债务行只带 projectId，页面显示人能看懂的名字） */
const projectNames = ref<Record<string, string>>({})
function projectName(projectId: string) {
  return projectNames.value[projectId] ?? (projectId ? projectId.slice(0, 8) + '…' : '—')
}

const SOURCE_LABEL: Record<string, string> = { log: '日志', arch_rule: '架构·规则', arch_ai: '架构·AI' }
function sourceLabel(source: string | null | undefined) {
  return (source && SOURCE_LABEL[source]) || source || '—'
}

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

/**
 * 去派发 = 切到这条技术债所在的团队项目，并在 Issues 页直接打开它的详情（在那里指派给人或智能体）。
 * 走全站共享的「当前团队项目」+ 跨页打开请求，不带 ?project= 参数：
 * 页面按 fullPath 缓存，带参数会多存一份实例。
 * 这个项目当前用户看不到时（理论上不该出现）：不切项目，明说一声，别让人以为打开的是那条。
 */
function goIssue(issue: TeamIssue) {
  if (teamStore.projects.some(p => p.id === issue.projectId)) {
    teamStore.setCurrent(issue.projectId)
    teamStore.requestOpenIssue(issue.id)
    router.push('/team/issues')
    return
  }
  ElMessage.warning(`这条技术债所在的团队项目（${projectName(issue.projectId)}）你看不到，没有切换项目`)
  router.push('/team/issues')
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

onMounted(async () => {
  loadKpi()
  loadBoard()
  // 项目名称取自全站共享的团队项目清单（各页面共用同一次加载）
  await teamStore.load()
  projectNames.value = Object.fromEntries(teamStore.projects.map(p => [p.id, p.name]))
  // 清单里没有的（看不到的项目）用项目目录补齐：别在表格里露截断的内部 id（2026-12-16 角色复测）
  try {
    const all = await teamApi.discoverProjects()
    for (const d of all) projectNames.value[d.id] = d.name
  } catch { /* 目录拿不到就保留可见项目的名字 */ }
})
</script>

<style scoped>
/* P8：根因摘要单元格（第一句 + 展开按钮），行高不再被长文本撑爆 */
.rootcause-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.rootcause-first {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  font-size: 12px;
  line-height: 1.5;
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
