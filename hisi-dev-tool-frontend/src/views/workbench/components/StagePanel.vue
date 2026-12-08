<script setup lang="ts">
/** 一个阶段的产物面板：按阶段键渲染 checkpoint 里的内容。 */
import { computed } from 'vue'
import type { ProposalOption, WorkbenchItem } from '@/types/workbench'

const props = defineProps<{ stageKey: string; stageLabel: string; output: Record<string, any> | null; item: WorkbenchItem | null }>()
const emit = defineEmits<{ (e: 'confirm', optionId: string, push: boolean): void }>()

const options = computed<ProposalOption[]>(() => {
  const raw = props.output?.options
  return Array.isArray(raw) ? (raw as ProposalOption[]) : []
})
const testCases = computed<any[]>(() => {
  const raw = props.output?.testCases
  return Array.isArray(raw) ? raw : []
})
const typeLabel: Record<string, string> = { repro: '复现用例', unit: '单元用例', api: 'API 链路用例', e2e: '前端 E2E 用例' }
const riskLabel: Record<string, string> = { low: '低', medium: '中', high: '高' }
const anchors = computed<any[]>(() => {
  const raw = props.output?.anchors
  return Array.isArray(raw) ? raw : []
})
const comparisonRows = computed<any[]>(() => {
  const raw = props.output?.comparison
  return Array.isArray(raw) ? raw : []
})
const verdictMeta: Record<string, { label: string; cls: string }> = {
  FIXED: { label: '已修复', cls: 'ok' },
  ALREADY_PASSED: { label: '基线已通过', cls: 'ok' },
  NEW_PASSED: { label: '新增通过', cls: 'ok' },
  PRE_EXISTING_FAILURE: { label: '既有故障（不阻断）', cls: 'warn' },
  REGRESSION: { label: '回归退化', cls: 'bad' },
  STILL_FAILING: { label: '仍未修复', cls: 'bad' },
  FAILED_NO_BASELINE: { label: '无基线失败', cls: 'bad' },
}
function formatOutcome(status: unknown, error: unknown, passed: unknown): string {
  if (status != null) return String(status)
  if (error) return String(error).slice(0, 48)
  if (passed === true) return '通过'
  if (passed === false) return '失败'
  return '-'
}
</script>

<template>
  <div class="sp">
    <p v-if="!output" class="sp-empty">该阶段还没有产物</p>

    <template v-else-if="stageKey === 'evidence'">
      <ul class="anchors">
        <li v-for="a in anchors" :key="a.id"><code>[{{ a.id }}]</code> {{ a.text }}</li>
      </ul>
      <p class="sp-line" v-if="output">
        图谱：{{ output.graphStatus === 'found' ? '已命中' : '未命中（保留待办自带证据）' }}
        · 置信度 {{ output.confidence }}
      </p>
    </template>

    <div v-else-if="stageKey === 'proposal'" class="options">
      <div v-for="p in options" :key="p.id" class="option">
        <div class="option-body">
          <div class="option-title">
            {{ p.id }} · {{ p.title }}<span v-if="p.id === output?.recommendation" class="rec">推荐</span>
          </div>
          <div class="option-sum">{{ p.summary }}</div>
          <div class="option-meta">风险 {{ riskLabel[p.risk] ?? p.risk }} · 预计 {{ p.effort }} · 触及 {{ p.touchedFiles }} 个文件</div>
        </div>
      </div>
    </div>

    <div v-else-if="stageKey === 'spec'" class="doc">
      <h5>目标</h5>
      <p>{{ output.goal }}</p>
      <h5>验收标准</h5>
      <ul>
        <li v-for="(a, i) in output.acceptanceCriteria || []" :key="i">{{ a }}</li>
      </ul>
      <h5>测试用例（Spec 阶段确定，回归与 E2E 只执行这份清单）</h5>
      <table class="tc">
        <tbody>
          <tr v-for="(tc, i) in testCases" :key="i">
            <td class="tc-type">{{ typeLabel[tc.type] ?? tc.type }}</td>
            <td>
              <b>{{ tc.name }}</b>
              <div class="tc-target"><code>{{ tc.target }}</code></div>
              <div class="tc-verify">{{ tc.verify }}</div>
            </td>
          </tr>
        </tbody>
      </table>
      <h5 v-if="output.nonGoals?.length">非目标</h5>
      <ul v-if="output.nonGoals?.length">
        <li v-for="(n, i) in output.nonGoals" :key="i">{{ n }}</li>
      </ul>
    </div>

    <ul v-else-if="stageKey === 'tasks'" class="tasks">
      <li v-for="(t, i) in output.tasks || []" :key="i">
        <span class="task-idx">{{ Number(i) + 1 }}</span>
        <div>
          <div>{{ t.title }}</div>
          <div class="tc-target" v-if="t.file"><code>{{ t.file }}</code><span v-if="t.verify"> · {{ t.verify }}</span></div>
        </div>
      </li>
    </ul>

    <div v-else-if="stageKey === 'develop'" class="doc">
      <p class="sp-line">分支 <code>{{ output.branch }}</code> · worktree <code>{{ output.worktree }}</code></p>
      <ul class="files">
        <li v-for="f in output.changedFiles || []" :key="f"><code>{{ f }}</code></li>
      </ul>
    </div>

    <div v-else-if="stageKey === 'tests'" class="doc">
      <p v-if="output?.reason" class="sp-muted">未通过：{{ output.reason }}</p>
      <div class="metrics">
        <div><b>{{ output?.surefire?.tests ?? '-' }}</b><span>用例</span></div>
        <div><b>{{ output?.surefire?.failures ?? '-' }}</b><span>失败</span></div>
        <div><b>{{ output?.surefire?.errors ?? '-' }}</b><span>错误</span></div>
      </div>
      <ul v-if="output?.surefire?.failed?.length" class="failed-list">
        <li v-for="f in output.surefire.failed" :key="f"><code>{{ f }}</code></li>
      </ul>
    </div>

    <div v-else-if="stageKey === 'e2e'" class="doc">
      <ul class="steps">
        <li v-for="(s, i) in output.steps || []" :key="i"
          :class="{ bad: s.includes('失败') || s.includes('没有') }">{{ s }}</li>
      </ul>
      <p v-if="output.reason" class="sp-muted">未通过：{{ output.reason }}</p>
      <div v-if="output.mergeAnalysis" class="ma">
        <div class="sub">合入分析测试点</div>
        <p v-if="output.mergeAnalysis.failed" class="sp-line">
          <span class="bad">合入分析失败：{{ output.mergeAnalysis.rootCause }}</span>
          <template v-if="output.mergeAnalysis.fallback === 'model'">
            · 已由模型完成影响分析，产出 {{ output.mergeAnalysis.pointCount }} 条测试点
          </template>
          <template v-else>
            · 模型兜底也失败（{{ output.mergeAnalysis.fallbackError }}），按 Spec 用例执行
          </template>
        </p>
        <template v-else>
          <p class="sp-line">
            修复分支 <code>{{ output.mergeAnalysis.sourceBranch }}</code>
            → 基线 <code>{{ output.mergeAnalysis.baseBranch }}</code>
            · 变更文件 {{ output.mergeAnalysis.diffFiles }} 个
            · 受影响入口 {{ output.mergeAnalysis.affectedEntryCount }}
            · 测试点 {{ output.mergeAnalysis.pointCount }} 条
            · 跳过 {{ output.mergeAnalysis.skippedCount }} · 风险 {{ output.mergeAnalysis.riskLevel }}
          </p>
          <ul v-if="output.mergeAnalysis.groups?.length" class="ma-groups">
            <li v-for="g in output.mergeAnalysis.groups" :key="g.name">
              {{ g.name }} · <b>{{ g.riskLevel }}</b> · {{ g.testCaseCount }} 条用例
              <code v-if="g.urlPattern">{{ g.urlPattern }}</code>
            </li>
          </ul>
          <ul v-if="output.mergeAnalysis.skipped?.length" class="ma-skipped">
            <li v-for="s in output.mergeAnalysis.skipped" :key="s.name">{{ s.name }} — {{ s.reason }}</li>
          </ul>
        </template>
      </div>
      <template v-if="comparisonRows.length">
        <div class="sub">
          基线对照（修复前 vs 修复后）
          <template v-if="output.comparisonSummary">
            · 已修复 {{ output.comparisonSummary.fixed ?? 0 }}
            · 基线已通过 {{ output.comparisonSummary.alreadyPassed ?? 0 }}
            <template v-if="output.comparisonSummary.newPassed">· 新增通过 {{ output.comparisonSummary.newPassed }}</template>
            <template v-if="output.comparisonSummary.preExistingFailure">
              · <span class="warn">既有故障 {{ output.comparisonSummary.preExistingFailure }}（不阻断）</span>
            </template>
            <template v-if="output.comparisonSummary.regression">
              · <span class="bad">回归 {{ output.comparisonSummary.regression }}</span>
            </template>
            <template v-if="output.comparisonSummary.stillFailing">
              · <span class="bad">仍未修复 {{ output.comparisonSummary.stillFailing }}</span>
            </template>
          </template>
        </div>
        <table class="tc">
          <thead>
            <tr>
              <th>用例</th>
              <th>修复前（基线）</th>
              <th>修复后</th>
              <th>对照结论</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(r, idx) in comparisonRows" :key="r.request || r.name || idx">
              <td>
                {{ r.name }} <code>{{ r.request }}</code>
                <span class="tc-src">{{ r.source === 'spec' ? 'Spec' : '合入分析' }}</span>
              </td>
              <td class="tc-stat" :class="r.beforePassed === true ? 'ok' : r.beforePassed === false ? 'bad' : 'sp-muted'">
                {{ r.beforePassed == null ? '未采' : formatOutcome(r.beforeStatus, r.beforeError, r.beforePassed) }}
              </td>
              <td class="tc-stat" :class="r.afterPassed ? 'ok' : 'bad'">
                {{ formatOutcome(r.afterStatus, r.afterError, r.afterPassed) }}
                <span v-if="r.expected" class="sp-muted">（期望 {{ r.expected }}）</span>
              </td>
              <td class="tc-type" :class="verdictMeta[r.verdict]?.cls || ''">
                {{ verdictMeta[r.verdict]?.label ?? r.verdict }}
              </td>
            </tr>
          </tbody>
        </table>
      </template>
      <template v-else-if="output.apiResults?.length">
        <div class="sub">API 用例</div>
        <table class="tc">
          <tbody>
            <tr v-for="r in output.apiResults" :key="r.name">
              <td class="tc-type" :class="r.passed ? 'ok' : 'bad'">{{ r.passed ? '✓' : '✗' }}</td>
              <td>
                {{ r.name }} <code>{{ r.request }}</code>
                <template v-if="r.status">→ {{ r.status }}（期望 {{ r.expected }}）</template>
                <span v-else class="bad"> · {{ r.error }}</span>
              </td>
            </tr>
          </tbody>
        </table>
      </template>
      <p v-if="output.frontendE2e" class="sp-line">前端 E2E：{{ output.frontendE2e.summary }}</p>
    </div>

    <div v-else-if="stageKey === 'ship'" class="doc">
      <p class="sp-line">分支 <code>{{ output.branch }}</code></p>
      <p class="sp-line">提交 <code>{{ output.commit }}</code></p>
      <p class="sp-line">{{ output.pushed ? '已推送到 origin' : '仅本地提交' }} · 不自动合并主干</p>
    </div>

    <p v-else class="sp-empty">产物：{{ JSON.stringify(output).slice(0, 300) }}</p>
  </div>
</template>

<style scoped>
.sp { font-size: 13px; line-height: 1.65; min-width: 0; }
.sp-empty, .sp-muted { color: var(--el-text-color-placeholder); }
.sp-line { margin-top: 6px; }
code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; background: var(--el-fill-color-light); padding: 1px 5px; border-radius: 4px; word-break: break-all; }
.anchors, .tasks, .failed-list, .ma-groups, .ma-skipped { list-style: none; display: grid; gap: 5px; }
.ma-skipped { color: var(--el-text-color-placeholder); }
.options { display: grid; gap: 8px; }
.option { display: flex; gap: 10px; padding: 8px 10px; border: 1px solid var(--el-border-color); border-radius: 6px; }
.option-title { font-weight: 600; }
.rec { margin-left: 6px; font-size: 11px; font-weight: 500; color: var(--color-accent-hover); background: var(--el-color-primary-light-8); border-radius: 3px; padding: 0 5px; }
.option-sum { color: var(--el-text-color-regular); }
.option-meta { color: var(--el-text-color-secondary); font-size: 12px; }
.doc h5 { font-size: 12px; color: var(--el-text-color-secondary); margin: 8px 0 2px; font-weight: 500; }
.doc ul { padding-left: 18px; }
.metrics { display: flex; gap: 24px; margin-top: 6px; }
.metrics div { display: flex; flex-direction: column; }
.metrics b { font-size: 16px; }
.metrics span { color: var(--el-text-color-secondary); font-size: 12px; }
.tc { width: 100%; border-collapse: collapse; margin-top: 4px; }
.tc th { text-align: left; padding: 5px 8px; border-bottom: 1px solid var(--el-border-color-lighter); font-size: 12px; color: var(--el-text-color-secondary); font-weight: 500; white-space: nowrap; }
.tc td { padding: 5px 8px; border-bottom: 1px solid var(--el-fill-color-light); vertical-align: top; }
.tc-stat { white-space: nowrap; }
.tc-type { white-space: nowrap; color: var(--el-text-color-secondary); font-size: 12px; width: 110px; }
.tc-type.ok, .tc .ok { color: var(--color-success); }
.tc-type.warn, .warn { color: var(--el-color-warning); }
.tc-type.bad { color: var(--color-danger); }
.tc-src { margin-left: 6px; font-size: 11px; color: var(--el-text-color-secondary); background: var(--el-fill-color-light); padding: 0 5px; border-radius: 3px; }
.tc-target { font-size: 12px; color: var(--el-text-color-secondary); }
.tc-verify { font-size: 12px; color: var(--el-text-color-regular); }
.tasks li { display: flex; gap: 8px; align-items: baseline; }
.task-idx { color: var(--el-color-primary); font-size: 12px; width: 14px; }
.files { list-style: none; display: grid; gap: 3px; }
.steps { list-style: none; }
.steps li.bad, .tc .bad { color: var(--color-danger); }
.sub { font-size: 12px; color: var(--el-text-color-secondary); margin-top: 8px; }
</style>
