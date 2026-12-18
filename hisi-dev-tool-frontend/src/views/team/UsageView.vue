<template>
  <div class="usage">
    <TeamPageHeader title="用量看板"
      description="团队的模型用量：总览、按天趋势，以及按模型 / 按成员 / 按项目的拆分。">
      <el-select v-model="days" style="width: 120px" @change="load">
        <el-option :value="7" label="近 7 天" />
        <el-option :value="30" label="近 30 天" />
      </el-select>
    </TeamPageHeader>

    <div class="cards">
      <div class="stat-card">
        <div class="stat-num">{{ fmt(summary?.total.tasks) }}</div>
        <div class="stat-label">任务数</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ fmt(summary?.total.in_tokens) }}</div>
        <div class="stat-label">输入 token</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ fmt(summary?.total.out_tokens) }}</div>
        <div class="stat-label">输出 token</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ fmt(Math.round((summary?.total.duration_ms ?? 0) / 60000)) }}</div>
        <div class="stat-label">耗时（分钟）</div>
      </div>
    </div>

    <h3 class="section-title">趋势（按天）</h3>
    <el-table :data="trend" size="small" max-height="300">
      <el-table-column prop="day" label="日期" width="120" />
      <el-table-column label="token（输入 + 输出）" min-width="220">
        <template #default="{ row }">
          <div class="bar-cell">
            <span class="bar" :style="{ width: barWidth(row) + '%' }" />
            <span class="bar-num">{{ fmt(Number(row.in_tokens) + Number(row.out_tokens)) }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="任务数" width="90">
        <template #default="{ row }">{{ fmt(row.tasks) }}</template>
      </el-table-column>
    </el-table>

    <div class="split">
      <section>
        <h3 class="section-title">按模型<span class="muted" style="margin-left:8px;font-size:12px;font-weight:normal">（历史任务未记录模型的显示「未知」）</span></h3>
        <el-table :data="summary?.byModel ?? []" size="small">
          <el-table-column label="模型" min-width="140">
            <template #default="{ row }">{{ row.keyLabel || row.key }}</template>
          </el-table-column>
          <el-table-column label="输入" width="110"><template #default="{ row }">{{ fmt(row.in_tokens) }}</template></el-table-column>
          <el-table-column label="输出" width="110"><template #default="{ row }">{{ fmt(row.out_tokens) }}</template></el-table-column>
          <el-table-column label="任务" width="80"><template #default="{ row }">{{ fmt(row.tasks) }}</template></el-table-column>
        </el-table>
      </section>
      <section>
        <h3 class="section-title">按成员</h3>
        <el-table :data="summary?.byUser ?? []" size="small">
          <el-table-column label="成员" min-width="140">
            <template #default="{ row }">{{ row.keyLabel || row.key }}</template>
          </el-table-column>
          <el-table-column label="输入" width="110"><template #default="{ row }">{{ fmt(row.in_tokens) }}</template></el-table-column>
          <el-table-column label="输出" width="110"><template #default="{ row }">{{ fmt(row.out_tokens) }}</template></el-table-column>
          <el-table-column label="任务" width="80"><template #default="{ row }">{{ fmt(row.tasks) }}</template></el-table-column>
        </el-table>
      </section>
      <section>
        <h3 class="section-title">按项目</h3>
        <el-table :data="summary?.byProject ?? []" size="small">
          <el-table-column label="项目" min-width="140">
            <template #default="{ row }">{{ row.keyLabel || row.key }}</template>
          </el-table-column>
          <el-table-column label="输入" width="110"><template #default="{ row }">{{ fmt(row.in_tokens) }}</template></el-table-column>
          <el-table-column label="输出" width="110"><template #default="{ row }">{{ fmt(row.out_tokens) }}</template></el-table-column>
          <el-table-column label="任务" width="80"><template #default="{ row }">{{ fmt(row.tasks) }}</template></el-table-column>
        </el-table>
      </section>
    </div>
    <p v-if="summary && !summary.total.tasks" class="empty-line">近 {{ days }} 天还没有模型调用——智能体跑过任务后这里才有数据。</p>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type UsageSummary, type UsageTrendRow } from '@/api/team-ops'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

/** 用量看板（v7.0 体验补全）：数字加千分位；补上接口早已返回、页面却没展示的「按成员 / 按项目」两张表。 */
const summary = ref<UsageSummary | null>(null)
const trend = ref<UsageTrendRow[]>([])
const days = ref(7)

function fmt(n: number | string | undefined | null) {
  const v = Number(n ?? 0)
  return Number.isFinite(v) ? v.toLocaleString('zh-CN') : '—'
}

function barWidth(row: UsageTrendRow) {
  const max = Math.max(1, ...trend.value.map(t => Number(t.in_tokens) + Number(t.out_tokens)))
  return Math.round(((Number(row.in_tokens) + Number(row.out_tokens)) / max) * 100)
}

async function load() {
  try {
    const [s, t] = await Promise.all([teamOpsApi.usageSummary(), teamOpsApi.usageTrend(days.value)])
    summary.value = s
    trend.value = t
  } catch {
    ElMessage.error('加载用量失败')
  }
}

onMounted(load)
</script>

<style scoped>
.cards { display: flex; gap: 16px; margin-bottom: 12px; flex-wrap: wrap; }
.stat-card { flex: 1; min-width: 140px; padding: 16px; border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; background: var(--color-surface); }
.stat-num { font-size: 24px; font-weight: 600; }
.stat-label { color: var(--color-text-secondary, #8a8f98); font-size: 13px; margin-top: 4px; }
.section-title { margin: 16px 0 8px; font-size: 15px; }

.split {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
}

.bar-cell {
  position: relative;
  display: flex;
  align-items: center;
  height: 20px;
}

.bar {
  position: absolute;
  left: 0;
  top: 3px;
  bottom: 3px;
  min-width: 2px;
  border-radius: 3px;
  background: var(--color-accent-light);
}

.bar-num {
  position: relative;
  padding-left: 8px;
  font-size: var(--fs-12);
}

.empty-line {
  margin: 16px 0 0;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

@media (max-width: 1100px) {
  .split { grid-template-columns: minmax(0, 1fr); }
}
</style>
