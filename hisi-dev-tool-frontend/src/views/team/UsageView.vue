<template>
  <div class="usage">
    <div class="page-header">
      <h2>用量看板</h2>
      <el-select v-model="days" size="small" style="width: 120px" @change="load">
        <el-option :value="7" label="近 7 天" />
        <el-option :value="30" label="近 30 天" />
      </el-select>
    </div>

    <div class="cards">
      <div class="stat-card">
        <div class="stat-num">{{ summary?.total.tasks ?? 0 }}</div>
        <div class="stat-label">任务数</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ summary?.total.in_tokens ?? 0 }}</div>
        <div class="stat-label">输入 token</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ summary?.total.out_tokens ?? 0 }}</div>
        <div class="stat-label">输出 token</div>
      </div>
      <div class="stat-card">
        <div class="stat-num">{{ Math.round((summary?.total.duration_ms ?? 0) / 60000) }}</div>
        <div class="stat-label">分钟</div>
      </div>
    </div>

    <h3 class="section-title">趋势（按天）</h3>
    <el-table :data="trend" size="small" max-height="260">
      <el-table-column prop="day" label="日期" width="120" />
      <el-table-column prop="in_tokens" label="输入 token" />
      <el-table-column prop="out_tokens" label="输出 token" />
      <el-table-column prop="tasks" label="任务数" />
    </el-table>

    <h3 class="section-title">按模型</h3>
    <el-table :data="summary?.byModel ?? []" size="small">
      <el-table-column prop="key" label="模型" />
      <el-table-column prop="in_tokens" label="输入 token" />
      <el-table-column prop="out_tokens" label="输出 token" />
      <el-table-column prop="tasks" label="任务数" />
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type UsageSummary, type UsageTrendRow } from '@/api/team-ops'

const summary = ref<UsageSummary | null>(null)
const trend = ref<UsageTrendRow[]>([])
const days = ref(7)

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
.cards { display: flex; gap: 16px; margin-bottom: 20px; flex-wrap: wrap; }
.stat-card { flex: 1; min-width: 140px; padding: 16px; border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; }
.stat-num { font-size: 24px; font-weight: 600; }
.stat-label { color: var(--color-text-secondary, #8a8f98); font-size: 13px; margin-top: 4px; }
.section-title { margin: 20px 0 8px; font-size: 15px; }
</style>
