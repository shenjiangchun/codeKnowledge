<script setup lang="ts">
/**
 * 工作台：跨项目聚合的技术债待办 + SDD 自动修复。
 * 布局采用选定的原型 C「清零指挥台」：总览 → 项目×来源 → 待办表格（批量）→ 修复流水线；
 * 单条待办的决策上下文用原型 A 的右侧抽屉（为什么重要 → 证据 → 建议 → 自动修复）。
 */
import { computed, onActivated, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Monitor, Refresh, VideoPlay } from '@element-plus/icons-vue'
import { workbenchApi } from '@/api/workbench'
import { useAuthStore } from '@/stores/auth'
import { useWorkbenchStore } from '@/stores/workbench'
import type { WorkbenchItem, WorkbenchFixRun } from '@/types/workbench'
import SparkLine from './components/SparkLine.vue'
import ItemDetail from './components/ItemDetail.vue'
import RunMonitor from './components/RunMonitor.vue'
import { STATUS_FILTER_OPTIONS, STATUS_LABEL, rowVisible, syncNotice } from './itemStatus'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const store = useWorkbenchStore()
const loading = ref(false)
const syncing = ref(false)

const projectFilter = ref('')
const onlyP0 = ref(false)
const query = ref('')
const sevFilter = ref('')
const srcFilter = ref('')
const statusFilter = ref('')
const selectedIds = ref<number[]>([])

const drawer = ref(false)
const detailItem = ref<WorkbenchItem | null>(null)
const monitor = ref<{ runId: number; item: WorkbenchItem } | null>(null)

const summary = computed(() => store.summary)
const items = computed(() => store.items)
const runs = computed(() => store.runs)

const today = new Date().toLocaleDateString('zh-CN', { month: 'long', day: 'numeric', weekday: 'long' })
const projectLabel = (path: string) => path.replace(/\\/g, '/').split('/').filter(Boolean).pop() ?? path

const projectStats = computed(() => {
  const map = new Map<string, { open: number; done: number; total: number }>()
  for (const item of items.value) {
    const stat = map.get(item.projectPath) ?? { open: 0, done: 0, total: 0 }
    stat.total++
    if (item.status === 'DONE') stat.done++
    if (item.status === 'NEW' || item.status === 'RUNNING' || item.status === 'WAITING') stat.open++
    map.set(item.projectPath, stat)
  }
  return [...map.entries()].sort((a, b) => b[1].open - a[1].open)
})

/** 已忽略 / 已消失的待办默认不列；在状态筛选里选中这个状态才列出来，这样才能找到并恢复它（见 itemStatus.ts）。 */
const rows = computed(() => {
  const q = query.value.trim().toLowerCase()
  return items.value
    .filter(i => rowVisible(i.status, statusFilter.value))
    .filter(i => !projectFilter.value || i.projectPath === projectFilter.value)
    .filter(i => !onlyP0.value || i.severity === 'P0')
    .filter(i => !sevFilter.value || i.severity === sevFilter.value)
    .filter(i => !srcFilter.value || i.source === srcFilter.value)
    .filter(i => !statusFilter.value || i.status === statusFilter.value)
    .filter(i => !q || i.title.toLowerCase().includes(q) || (i.location ?? '').toLowerCase().includes(q))
    .sort((a, b) => {
      const sev = { P0: 0, P1: 1, P2: 2 } as const
      return sev[a.severity] - sev[b.severity]
        || (a.status === 'WAITING' ? -1 : 0) - (b.status === 'WAITING' ? -1 : 0)
        || b.lastSeenAt - a.lastSeenAt
    })
})
const selectable = computed(() => rows.value.filter(r => r.status === 'NEW' && runOf(r)?.status !== 'QUEUED'))
const allChecked = computed(() => selectable.value.length > 0 && selectable.value.every(r => selectedIds.value.includes(r.id)))

// 在途 = 进行中 + 等确认 + 排队：三者都让 5 秒轮询保持运转，排队启动、状态变化才不会漏
const activeRuns = computed(() => runs.value.filter(r => ['RUNNING', 'WAITING_CONFIRM', 'QUEUED'].includes(r.status)))
const runOf = (item: WorkbenchItem) => runs.value.find(r => r.itemKey === item.itemKey)
const runPercent = (item?: WorkbenchItem) => {
  if (!item) return 0
  const run = runOf(item)
  if (!run) return 0
  if (run.status === 'DONE') return 100
  return Math.min(100, Math.round((Math.max(0, run.stageIndex) / 8) * 100))
}
const donePercent = computed(() => {
  const total = (summary.value?.total ?? 0)
  return total ? Math.round(((summary.value?.done ?? 0) / total) * 100) : 0
})
/** 后端的 long 计数到前端是字符串（"0" 也是真值），判断有没有要先转数字 */
const hasVanished = computed(() => Number(summary.value?.vanished ?? 0) > 0)
/** 8 个阶段的名字（与后端 WorkbenchStages 一致）。待办列表里的运行不带阶段清单，进度列用这份静态名字。 */
const STAGE_NAMES = ['代码实证', '方案确认', 'Spec 生成', '任务拆分', '迭代开发', '用例回归', '全链路 E2E', '提交推送']
const stageLabelOf = (stageIndex: number, status: string, stages?: { label: string }[]) => {
  if (status === 'QUEUED') return '排队中…'
  if (status === 'WAITING_CONFIRM') return '等你确认方案'
  if (status === 'DONE') return '完成'
  if (status === 'FAILED') return '失败'
  if (status === 'ABORTED') return '已中止'
  if (status === 'INTERRUPTED') return '已中断（可继续）'
  if (status === 'INVALID') return '待办不成立'
  return stages?.[stageIndex]?.label ?? STAGE_NAMES[stageIndex] ?? '…'
}
const chainText = (chain: string | null) => ({
  verified: '因果链已验证', stack_verified: '调用链与堆栈一致', at_throw_site: '根因落在抛出点',
  unverified: '尚未证实', confirmed: '智能体判定属实', detected: '规则检出',
}[chain ?? ''] ?? (chain ?? ''))
const confText = (c: string | null) => ({ high: '高', medium: '中', low: '低' }[c ?? ''] ?? (c ?? ''))
const hasTrend = (trend?: number[]) => !!trend && trend.some(v => v > 0)

async function load(force = false) {
  loading.value = true
  try {
    await store.load(force)
  } finally {
    loading.value = false
  }
}

async function sync() {
  syncing.value = true
  try {
    const result = await workbenchApi.sync()
    // 消失 / 重新出现的条数单独说：这是这一轮同步里最需要人知道的变化
    const notice = syncNotice(result)
    ElMessage.success({ message: notice.message, duration: notice.duration })
    await load(true)
  } finally {
    syncing.value = false
  }
}

/** 已忽略 / 已消失的待办恢复为待处理；恢复过的已消失待办不会再被自动判为消失。 */
async function restore(item: WorkbenchItem) {
  try {
    await workbenchApi.restore(item.id)
    ElMessage.success(item.status === 'VANISHED' ? '已恢复为待处理，之后的聚合不会再把它判为已消失' : '已恢复为待处理')
    await reloadKeepingDetail()
  } catch (e: any) {
    ElMessage.error(e.message || '恢复失败')
  }
}

/** 抽屉里改了状态（忽略、恢复）之后刷新列表，抽屉换成刷新后的那条，不关抽屉。 */
async function reloadKeepingDetail() {
  const openId = detailItem.value?.id
  await load(true)
  if (drawer.value && openId != null) {
    detailItem.value = items.value.find(i => i.id === openId) ?? detailItem.value
  }
}

function toggle(id: number) {
  selectedIds.value = selectedIds.value.includes(id)
    ? selectedIds.value.filter(k => k !== id)
    : [...selectedIds.value, id]
}
function toggleAll() {
  selectedIds.value = allChecked.value ? [] : selectable.value.map(r => r.id)
}

function openDetail(item: WorkbenchItem) {
  detailItem.value = item
  drawer.value = true
}

async function autofix(item: WorkbenchItem, quiet = false) {
  try {
    const run = await workbenchApi.autofix(item.id, false)
    if (!quiet) ElMessage.success(run.status === 'QUEUED' ? '在途修复已满，已加入排队' : '已在后台启动自动修复')
    store.applyRun(run)
    // 立刻把这行标成进行中：不等列表刷新，用户也不会再对它点一次「自动修复」；排队中的待办保持待处理
    const row = items.value.find(i => i.itemKey === run.itemKey)
    if (row) {
      row.currentRunId = run.id
      row.status = run.status === 'WAITING_CONFIRM' ? 'WAITING' : run.status === 'QUEUED' ? 'NEW' : 'RUNNING'
    }
    await load(true)
  } catch (e: any) {
    ElMessage.error(e.message || '启动自动修复失败')
  }
}

async function bulkFix() {
  try {
    const result = await workbenchApi.autofixBatch([...selectedIds.value], false)
    ElMessage.success(`已启动 ${result.started.length} 项${result.failed.length ? `，${result.failed.length} 项失败` : ''}`)
    selectedIds.value = []
    await load(true)
  } catch (e: any) {
    ElMessage.error(e.message || '批量启动失败')
  }
}

/** 一条运行对应的待办。刚点完「自动修复」时列表还没刷新、待办上还没有 currentRunId，所以退一步按 itemKey 找。 */
function itemOf(run: WorkbenchFixRun) {
  return items.value.find(i => i.currentRunId === run.id) ?? items.value.find(i => i.itemKey === run.itemKey)
}

function openMonitor(item: WorkbenchItem | undefined, run?: WorkbenchFixRun) {
  const target = run ?? (item?.currentRunId ? runs.value.find(r => r.id === item.currentRunId) : undefined)
  const runId = target?.id ?? item?.currentRunId
  // 找不到待办就不打开：监视器要用待办的标题和位置，传 undefined 会让整个页面渲染失败；
  // 较早清零的待办其 currentRunId 可能已滚出 runs 列表，直接传 runId 让 RunMonitor 自行拉 runDetail
  const owner = item ?? (target ? itemOf(target) : undefined)
  if (!runId || !owner) return
  monitor.value = { runId, item: owner }
}

/**
 * 从待办详情里打开监视器（查看方案 / 查看进展 / 查看修复记录）：先把详情抽屉收起。
 * 抽屉浮在监视器上方，不收起会盖住监视器右半边——阶段产物点不到、实时日志整个看不见
 * （2026-12-20 走查「查看修复记录」时看到）。
 */
function openMonitorFromDetail(item: WorkbenchItem) {
  drawer.value = false
  openMonitor(item)
}

/**
 * 处理从日志报告详情页（经 store.pendingHandoff）或深链（?itemId=...&autofix=1）跳到工作台的衔接动作。
 * 若带 query 进来，先转存到 store 再 replace 回纯 /workbench，让唯一的 keep-alive 实例消费，避免组件切走丢失弹窗状态。
 */
let handlingHandoff = false
async function handlePendingHandoff() {
  if (handlingHandoff) return
  const qItemId = Number(route.query.itemId)
  if (Number.isFinite(qItemId) && qItemId > 0) {
    // 转存会立刻触发下面盯着 pendingHandoff 的 watch；真的路由替换是异步的，watch 跑的时候 query 还在，
    // 再进来走的还是这个分支——一层套一层，页面报 Maximum recursive updates exceeded
    // （2026-12-21 深链打开监视器时复现）。所以转存、替换路由期间一直占着，替换完由这里接着消费
    handlingHandoff = true
    try {
      store.setPendingHandoff(qItemId, route.query.autofix === '1')
      await router.replace({ path: '/workbench' })
    } finally {
      handlingHandoff = false
    }
    await handlePendingHandoff()
    return
  }
  const handoff = store.consumePendingHandoff()
  if (!handoff) return
  handlingHandoff = true
  // 后端把 id 序列化成字符串（"49545"），而深链分支把它转成了 number：两边都按字符串比，两种来源的 itemId 才都能命中
  const isHandoffItem = (i: WorkbenchItem) => String(i.id) === String(handoff.itemId)
  try {
    // 强制刷新：报告页可能刚刚调过 workbenchApi.sync() 新增待办
    await load(true)
    const target = items.value.find(isHandoffItem)
    if (!target) return
    const existingRun = target.currentRunId ? runs.value.find(r => r.id === target.currentRunId) : undefined
    const canStart = target.status === 'NEW' || target.status === 'FAILED'
    if (handoff.autofix && authStore.isAdmin && canStart && existingRun?.status !== 'QUEUED') {
      await autofix(target)
      const latest = items.value.find(isHandoffItem)
      if (latest) openMonitor(latest)
    } else if (existingRun || target.currentRunId) {
      openMonitor(target, existingRun)
    } else {
      openDetail(target)
    }
  } finally {
    handlingHandoff = false
  }
}

// 有运行在途时定时刷新列表与总览：流水线条和待办状态跟着变（确认、完成、失败），不用手动点刷新
let pollTimer: ReturnType<typeof setInterval> | undefined
onMounted(async () => {
  if (store.pendingHandoff || route.query.itemId) {
    await handlePendingHandoff()
  } else {
    await load()
  }
  pollTimer = setInterval(() => {
    if (activeRuns.value.length) store.load(true)
  }, 5000)
})
onActivated(() => {
  if (store.pendingHandoff || route.query.itemId) handlePendingHandoff()
})
watch(() => store.pendingHandoff, (val) => {
  if (val && route.path === '/workbench') handlePendingHandoff()
})
onUnmounted(() => clearInterval(pollTimer))
</script>

<template>
  <div class="wb-page">
    <header class="wb-pagehead">
      <div class="wb-head-l">
        <h1 class="wb-title">工作台</h1>
        <p class="wb-sub">跨项目聚合的技术债待办与清零 · {{ today }}</p>
      </div>
      <div class="wb-actions">
        <el-button v-write size="small" :loading="syncing" @click="sync">立即聚合</el-button>
        <el-button size="small" :icon="Refresh" :loading="loading" @click="load(true)">刷新</el-button>
      </div>
    </header>

    <!-- V3 分组页签：待办与清零（本页）/ 会话（内置智能体的对话页）。修复运行在下方流水线与运行监视器里 -->
    <nav class="wb-tabs" aria-label="工作台分组">
      <span class="wb-tab on" aria-current="page">待办与清零</span>
      <router-link class="wb-tab" to="/ram/chat">会话</router-link>
    </nav>

    <section class="wb-card mission">
      <div class="m-stat">
        <span class="m-label">技术债余额</span>
        <b>{{ summary?.open ?? 0 }}</b>
        <span class="m-note">P0 {{ summary?.p0 ?? 0 }} · P1 {{ summary?.p1 ?? 0 }} · P2 {{ summary?.p2 ?? 0 }}</span>
      </div>
      <div class="m-stat">
        <span class="m-label">清零进度</span>
        <b>{{ donePercent }}%</b>
        <span class="m-note" :title="hasVanished ? '最新一轮来源产出里已经没有的待办，不计入余额，可以在状态筛选里找到并恢复' : ''">
          已清零 {{ summary?.done ?? 0 }} / 共 {{ summary?.total ?? 0 }}<template v-if="hasVanished"> · 已消失 {{ summary?.vanished }}</template>
        </span>
      </div>
      <div class="m-stat">
        <span class="m-label">近 7 天清零</span>
        <b>{{ summary?.cleared7d ?? 0 }}</b>
        <span class="m-note">{{ (summary?.cleared7d ?? 0) > 0 && (summary?.open ?? 0) > 0
          ? `按这个速度还需约 ${Math.ceil((summary?.open ?? 0) / Math.max(1, summary?.cleared7d ?? 0))} 周` : '还没有清零记录' }}</span>
      </div>
      <div class="m-stat">
        <span class="m-label">在途修复</span>
        <b>{{ summary?.running ?? 0 }}</b>
        <span class="m-note" :class="{ warn: summary?.waiting }">
          {{ summary?.waiting ? `${summary?.waiting} 个方案等你确认` : '全部自动推进中' }}<template v-if="summary?.queued"> · {{ summary?.queued }} 个排队中</template>
        </span>
      </div>
      <div class="m-ring" :style="{ background: `conic-gradient(var(--el-color-primary) ${donePercent}%, var(--el-border-color) 0)` }">
        <i><b>{{ donePercent }}%</b><span>已清零</span></i>
      </div>
      <div class="m-projects">
        <div class="m-sub">按项目（已清零 / 总数）</div>
        <button
          v-for="[path, stat] in projectStats"
          :key="path"
          class="m-proj"
          :class="{ on: projectFilter === path }"
          @click="projectFilter = projectFilter === path ? '' : path"
        >
          <span class="pname" :title="path">{{ projectLabel(path) }}</span>
          <span class="pbar"><i :style="{ width: (stat.done / Math.max(1, stat.total)) * 100 + '%' }" /></span>
          <span class="pnum">{{ stat.done }}/{{ stat.total }}</span>
        </button>
      </div>
    </section>

    <div class="wb-body">
      <section class="wb-card tbl">
        <div class="t-head">
          <b>待办</b><span class="wb-muted">{{ rows.length }} 项</span>
          <el-input v-model="query" size="small" placeholder="搜索标题或位置" clearable style="width: 220px" />
          <label class="r-check"><input v-model="onlyP0" type="checkbox" />只看 P0</label>
          <span class="spacer" />
          <template v-if="selectedIds.length">
            <span class="sel">已选 {{ selectedIds.length }} 项</span>
            <el-button v-write type="primary" size="small" :icon="VideoPlay" @click="bulkFix">批量自动修复</el-button>
          </template>
        </div>
        <div class="t-scroll">
          <table>
            <thead>
              <tr>
                <th class="w-check"><input type="checkbox" :checked="allChecked" :disabled="!selectable.length" @change="toggleAll" /></th>
                <th>
                  <div class="th-f">
                    <span>严重度</span>
                    <select v-model="sevFilter" class="th-sel" title="按严重度筛选">
                      <option value="">全部</option>
                      <option value="P0">P0</option>
                      <option value="P1">P1</option>
                      <option value="P2">P2</option>
                    </select>
                  </div>
                </th>
                <th>待办</th>
                <th>
                  <div class="th-f">
                    <span>项目</span>
                    <select v-model="projectFilter" class="th-sel" title="按项目筛选">
                      <option value="">全部</option>
                      <option v-for="[path] in projectStats" :key="path" :value="path">{{ projectLabel(path) }}</option>
                    </select>
                  </div>
                </th>
                <th>
                  <div class="th-f">
                    <span>来源</span>
                    <select v-model="srcFilter" class="th-sel" title="按来源筛选">
                      <option value="">全部</option>
                      <option value="log">日志</option>
                      <option value="arch_ai">架构·AI</option>
                      <option value="arch_rule">架构·规则</option>
                    </select>
                  </div>
                </th>
                <th>证据</th><th>近 7 日</th>
                <th>
                  <div class="th-f">
                    <span>状态 / 进度</span>
                    <select v-model="statusFilter" class="th-sel" title="按状态筛选">
                      <option value="">全部</option>
                      <option v-for="option in STATUS_FILTER_OPTIONS" :key="option.value" :value="option.value">{{ option.label }}</option>
                    </select>
                  </div>
                </th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in rows" :key="item.itemKey" :class="{ waiting: item.status === 'WAITING' }">
                <td class="w-check"><input type="checkbox" :checked="selectedIds.includes(item.id)" :disabled="item.status !== 'NEW'" @change="toggle(item.id)" /></td>
                <td><span class="wb-tag sev" :class="'sev-' + item.severity">{{ item.severity }}</span></td>
                <td class="c-title" @click="openDetail(item)">
                  <div class="t-title">{{ item.title }}</div>
                  <div class="wb-mono wb-muted">{{ item.location }}</div>
                  <div v-if="item.closeReason && (item.status === 'VANISHED' || item.status === 'IGNORED')" class="wb-reason">
                    {{ item.status === 'VANISHED' ? '已消失' : '已忽略' }}：{{ item.closeReason }}
                  </div>
                </td>
                <td class="c-proj" :title="item.projectPath">{{ projectLabel(item.projectPath) }}</td>
                <td><span class="wb-tag src" :class="'src-' + item.source">{{ item.source === 'log' ? '日志' : item.source === 'arch_ai' ? '架构·AI' : '架构·规则' }}</span></td>
                <td class="c-ev" :title="`${chainText(item.chainStatus)} · 置信度 ${confText(item.confidence)}`">
                  <span class="dots3" :class="item.confidence ?? ''"><i /><i /><i /></span>
                </td>
                <td><SparkLine v-if="hasTrend(item.trend)" :values="item.trend!" :width="48" :height="16" /><span v-else class="wb-muted">—</span></td>
                <td class="c-status">
                  <template v-if="item.status === 'RUNNING' || item.status === 'WAITING'">
                    <div class="prog"><i :style="{ width: runPercent(item) + '%' }" /></div>
                    <span>{{ stageLabelOf(runOf(item)?.stageIndex ?? 0, item.status) }}</span>
                  </template>
                  <span v-else-if="runOf(item)?.status === 'QUEUED'" class="wb-tag st-queued">排队中</span>
                  <span v-else class="wb-tag" :class="['st-' + item.status]" :title="item.closeReason || STATUS_LABEL[item.status]">{{ STATUS_LABEL[item.status] }}</span>
                </td>
                <td class="c-actions">
                  <el-button v-write v-if="item.status === 'NEW' && runOf(item)?.status !== 'QUEUED'" type="primary" link size="small" :icon="VideoPlay" @click="autofix(item)">自动修复</el-button>
                  <el-button v-else-if="item.status === 'NEW'" type="warning" link size="small" @click="openMonitor(item)">查看排队</el-button>
                  <el-button v-write v-else-if="item.status === 'FAILED'" type="primary" plain link size="small" :icon="VideoPlay" @click="autofix(item)">重试</el-button>
                  <el-button v-else-if="item.status === 'WAITING' || item.status === 'RUNNING'" type="warning" link size="small" @click="openMonitor(item)">查看进展</el-button>
                  <el-button v-write v-else-if="item.status === 'IGNORED' || item.status === 'VANISHED'" type="primary" plain link size="small" @click="restore(item)">恢复</el-button>
                  <el-button v-else link size="small" @click="openMonitor(item)">记录</el-button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>

    <footer class="wb-card pipe" v-if="activeRuns.length">
      <span class="pipe-title">修复流水线</span>
      <div class="tiles">
        <button
          v-for="run in activeRuns"
          :key="run.id"
          class="tile"
          :class="{ waiting: run.status === 'WAITING_CONFIRM', queued: run.status === 'QUEUED' }"
          @click="openMonitor(undefined, run)"
        >
          <i class="tile-dot" />
          <span class="tile-title">{{ itemOf(run)?.title }}</span>
          <b>{{ runPercent(itemOf(run)) }}%</b>
          <span class="tile-stage">{{ stageLabelOf(run.stageIndex, run.status) }}</span>
        </button>
      </div>
      <el-button size="small" :icon="Monitor" @click="activeRuns[0] && openMonitor(undefined, activeRuns[0])">运行监视器</el-button>
    </footer>

    <el-drawer v-model="drawer" size="520px" :with-header="false">
      <ItemDetail v-if="detailItem" :item="detailItem" @autofix="autofix(detailItem!)" @monitor="openMonitorFromDetail(detailItem!)" @changed="reloadKeepingDetail" />
    </el-drawer>

    <RunMonitor v-if="monitor" :run-id="monitor.runId" :item="monitor.item" @close="monitor = null" />
  </div>
</template>

<style scoped>
.wb-page { display: flex; flex-direction: column; gap: 12px; min-height: calc(100vh - 96px); }
.wb-pagehead { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.wb-head-l { min-width: 0; }
.wb-title { font-family: var(--font-display); font-size: var(--fs-20); font-weight: 600; line-height: 1.3; margin: 0; }
.wb-sub { color: var(--el-text-color-secondary); font-size: var(--fs-14); margin: 2px 0 0; max-width: 65ch; }
.wb-actions { display: flex; gap: 8px; flex: none; }
/* V3 分组页签 */
.wb-tabs { display: flex; gap: 2px; border-bottom: 1px solid var(--el-border-color); }
.wb-tab { display: inline-flex; align-items: center; height: 34px; padding: 0 12px; border: 0; border-bottom: 2px solid transparent; background: transparent; color: var(--el-text-color-secondary); font-size: var(--fs-14); font-weight: 500; letter-spacing: 0.02em; cursor: pointer; white-space: nowrap; margin-bottom: -1px; text-decoration: none; }
.wb-tab:hover { color: var(--el-text-color-primary); }
.wb-tab.on { color: var(--el-text-color-primary); border-bottom-color: var(--el-text-color-primary); }
.wb-card { background: var(--color-surface); border: 1px solid var(--el-border-color); border-radius: var(--radius-md); min-width: 0; }
.wb-muted { color: var(--el-text-color-secondary); font-weight: normal; }
.wb-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
.wb-tag { display: inline-flex; align-items: center; height: 20px; padding: 0 7px; border-radius: 4px; font-size: 12px; font-weight: 500; line-height: 1; white-space: nowrap; }
.sev-P0 { background: var(--el-color-danger-light-9); color: var(--color-danger); }
.sev-P1 { background: var(--el-color-warning-light-9); color: var(--color-warn); }
.sev-P2 { background: var(--el-fill-color-light); color: var(--el-text-color-regular); }
.src-log { background: #f5f3ff; color: #6d28d9; }
.src-arch_ai { background: #f0fdfa; color: #0f766e; }
.src-arch_rule { background: #ecfeff; color: #155e75; }
.st-NEW { background: var(--el-fill-color-light); color: var(--el-text-color-regular); }
.st-RUNNING { background: var(--el-color-primary-light-8); color: var(--color-accent-hover); }
.st-WAITING { background: var(--el-color-warning-light-7); color: var(--color-warn); }
.st-DONE { background: var(--el-color-success-light-7); color: var(--color-success); }
.st-FAILED, .st-ABORTED { background: var(--el-color-danger-light-7); color: var(--color-danger); }
.st-queued { background: var(--el-fill-color-light); color: var(--el-text-color-secondary); }
.st-IGNORED, .st-VANISHED { background: var(--el-fill-color-light); color: var(--el-text-color-placeholder); }
.wb-reason { margin-top: 2px; font-size: 12px; color: var(--el-text-color-secondary); max-width: 52ch; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.iter { background: #eef2ff; color: #4338ca; }
.pulse { animation: pulse 1.6s ease-in-out infinite; }
@keyframes pulse { 50% { box-shadow: 0 0 0 4px #fde68a; } }

/* 总览 */
.mission { display: grid; grid-template-columns: repeat(4, minmax(104px, 0.8fr)) 76px minmax(340px, 1.5fr); gap: 18px; align-items: center; padding: 14px 18px; }
.m-stat { display: flex; flex-direction: column; gap: 2px; }
.m-label { font-size: 12px; color: var(--el-text-color-secondary); }
.m-stat b { font-family: var(--font-display); font-size: var(--fs-24); line-height: 1.15; letter-spacing: -0.01em; font-variant-numeric: tabular-nums; }
.m-note { font-size: 12px; color: var(--el-text-color-secondary); }
.m-note.warn { color: var(--color-warn); font-weight: 600; }
.m-ring { width: 76px; height: 76px; border-radius: 50%; display: grid; place-items: center; }
.m-ring i { width: 58px; height: 58px; border-radius: 50%; background: #fff; display: flex; flex-direction: column; align-items: center; justify-content: center; font-style: normal; }
.m-ring b { font-size: 14px; color: var(--color-accent-hover); }
.m-ring span { font-size: 10px; color: var(--el-text-color-secondary); }
.m-sub { font-size: 11px; color: var(--el-text-color-secondary); margin-bottom: 6px; grid-column: 1 / -1; }
.m-projects { display: grid; grid-template-columns: 1fr 1fr; gap: 4px 16px; }
.m-proj { display: grid; grid-template-columns: minmax(0, 1fr) 44px 32px; align-items: center; gap: 8px; border: 0; background: transparent; font-size: 12px; color: var(--el-text-color-regular); padding: 2px 6px; border-radius: 5px; cursor: pointer; text-align: left; }
.m-proj:hover, .m-proj.on { background: var(--el-color-primary-light-9); color: var(--color-accent-hover); }
.pname { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pbar { height: 5px; border-radius: 3px; background: var(--el-border-color); overflow: hidden; }
.pbar i { display: block; height: 100%; background: var(--el-color-primary); }
.pnum { font-variant-numeric: tabular-nums; color: var(--el-text-color-secondary); }

/* 表格 */
.wb-body { display: flex; flex: 1; min-height: 320px; }
.tbl { display: flex; flex-direction: column; min-height: 0; flex: 1; }
.t-head { display: flex; align-items: center; gap: 12px; padding: 9px 14px; border-bottom: 1px solid var(--el-fill-color-light); font-size: 13px; }
.r-check { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--el-text-color-regular); }
.r-check input { accent-color: var(--el-color-primary); }
.spacer { flex: 1; }
.sel { color: var(--color-accent-hover); font-weight: 600; }
.t-scroll { flex: 1; overflow: auto; }
table { width: 100%; border-collapse: collapse; font-size: 13px; }
th { position: sticky; top: 0; background: var(--color-surface); text-align: left; font-weight: 500; font-size: var(--fs-12); color: var(--el-text-color-secondary); padding: 7px 10px; border-bottom: 1px solid var(--el-border-color); white-space: nowrap; z-index: 1; }
.th-f { display: flex; flex-direction: column; gap: 3px; }
.th-sel { border: 1px solid var(--el-border-color); border-radius: 4px; background: #fff; color: var(--el-text-color-regular); font-size: 11px; padding: 1px 4px; max-width: 104px; cursor: pointer; }
.th-sel:focus { outline: 1px solid var(--el-color-primary); }
td { padding: 8px 10px; border-bottom: 1px solid var(--el-fill-color-light); vertical-align: middle; }
tbody tr:hover { background: var(--el-fill-color-extra-light); }
tr.waiting { background: var(--el-color-warning-light-9); }
.w-check { width: 34px; text-align: center; }
input[type='checkbox'] { accent-color: var(--el-color-primary); }
.t-title { max-width: 430px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.c-title { cursor: pointer; }
.c-title .wb-mono { font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 430px; }
.c-proj { font-size: 12px; color: var(--el-text-color-regular); white-space: nowrap; max-width: 130px; overflow: hidden; text-overflow: ellipsis; }
.dots3 { display: inline-flex; gap: 3px; }
.dots3 i { width: 7px; height: 7px; border-radius: 50%; background: var(--el-border-color-hover); }
.dots3.high i { background: var(--color-success); }
.dots3.medium i:nth-child(-n + 2) { background: var(--color-warn); }
.dots3.low i:nth-child(1) { background: var(--color-danger); }
.c-status { min-width: 160px; }
.prog { height: 4px; border-radius: 2px; background: var(--el-border-color); margin-bottom: 4px; overflow: hidden; }
.prog i { display: block; height: 100%; background: var(--el-color-primary); }
.c-status span:not(.wb-tag) { font-size: 12px; color: var(--color-accent-hover); }
.c-actions { white-space: nowrap; width: 96px; }

/* 流水线 */
/* 有运行时吸在视口底部：窄屏下内容再长，流水线与监视器入口也始终可见 */
.pipe { display: flex; align-items: center; gap: 12px; padding: 8px 14px; position: sticky; bottom: 10px; z-index: 5; box-shadow: 0 -4px 16px rgba(17, 24, 39, 0.08); }
.pipe-title { font-weight: 600; font-size: 13px; flex-shrink: 0; }
.tiles { display: flex; gap: 8px; overflow-x: auto; flex: 1; min-width: 0; }
/* 窄屏（侧边栏占了大部分宽度）：标题、运行条目、监视器入口上下排开，条目占满一行，不被挤成看不见 */
@media (max-width: 720px) {
  .pipe { flex-direction: column; align-items: stretch; }
  .tiles { flex: none; }
}
.tile { display: grid; grid-template-columns: auto minmax(0, 170px) auto; align-items: center; gap: 3px 8px; padding: 5px 10px; border: 1px solid var(--el-border-color); border-radius: 8px; background: #fff; cursor: pointer; text-align: left; flex-shrink: 0; max-width: 100%; }
.tile.waiting { border-color: var(--color-warn); background: var(--el-color-warning-light-9); }
.tile.queued { border-color: var(--el-text-color-placeholder); background: var(--el-fill-color-extra-light); }
.tile-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--el-color-primary); }
.tile.waiting .tile-dot { background: var(--color-warn); animation: blink 1.4s infinite; }
.tile.queued .tile-dot { background: var(--el-text-color-placeholder); }
.tile-title { font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--el-text-color-primary); }
.tile-stage { grid-column: 2; font-size: 12px; color: var(--el-text-color-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.tile b { font-size: 12px; color: var(--color-accent-hover); font-variant-numeric: tabular-nums; }
@keyframes blink { 50% { opacity: 0.25; } }
</style>

.center-list { max-height: 360px; overflow: auto; }
.center-row { display: flex; align-items: center; gap: 8px; padding: 6px 2px; border-bottom: 1px dashed var(--el-border-color); }
.center-row:last-child { border-bottom: 0; }
.center-kind { flex: none; font-size: 12px; color: var(--el-text-color-secondary); }
.center-title { flex: 1; min-width: 0; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.center-queue { flex: none; font-size: 12px; color: var(--color-warn); }
.center-empty { padding: 12px 2px; }
