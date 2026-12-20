<script setup lang="ts">
import { computed, onActivated, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Check } from '@element-plus/icons-vue'
import { agentApi, type AgentItem } from '@/api/agent'
import { inboxApi, type InboxItem } from '@/api/inbox'
import { issueApi, type TeamIssue } from '@/api/issue'
import { teamApi, type TeamMember, type ProjectRequest } from '@/api/team'
import { teamOpsApi, type DocRow, type RuntimeRow, type SquadRow, type TaskRow } from '@/api/team-ops'
import {
  canCancelTask, queuedTaskHint, taskActivity, taskProgress, taskStatusLabel, taskStatusTagType,
} from '@/api/taskStatus'
import { notifyApiError } from '@/api/apiError'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { useTeamStore } from '@/stores/team'
import { useShell } from '@/composables/useShell'
import { ISSUE_STATUSES, priorityLabel, priorityTagType, statusLabel, statusTagType } from '@/views/team/issueText'
import { buildOnboardingSteps, type OnboardingInput, type OnboardingStep } from '@/views/team/onboarding'
import { activeTasks, isMyIssue, summarizeMyOpenIssues, type ProjectIssues } from '@/views/team/homeSummary'
import { projectRequestStatusLabel, projectRequestTagType } from '@/views/team/projectRequests'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import { NAV_GROUPS, type NavItem } from '@/components/layout/nav'
import UserAvatar from '@/components/team/UserAvatar.vue'
import TeamProjectCreateDialog from '@/components/team/TeamProjectCreateDialog.vue'

/** 状态分布条用的状态名；列表、抽屉用的是同一份（views/team/issueText） */
const STATUSES = ISSUE_STATUSES

/**
 * 首页总览（v7.0 体验补全）：登录后的落地页。回答三个问题——
 * ① 我是第一次用，该从哪开始？（上手清单，按**角色**和本人数据判断哪步没做）
 * ② 有什么等我处理？（我负责的 issue / 未读 / 等我决策 / 进行中的智能体任务；多项目成员跨项目汇总）
 * ③ 这个平台能干什么？（按导航分组的能力入口卡片，每张一句话）
 * 取代原先一登录就落到技术债清零表（243 条 P0）的体验。
 */
const router = useRouter()
const authStore = useAuthStore()
const appStore = useAppStore()
const teamStore = useTeamStore()
const names = usePeopleNames()
const { projectOpen, pendingCreate } = useShell()

const ready = ref(false)
const members = ref<TeamMember[]>([])
const agents = ref<AgentItem[]>([])
const runtimes = ref<RuntimeRow[]>([])
const tasks = ref<TaskRow[]>([])
const issues = ref<TeamIssue[]>([])
const inbox = ref<InboxItem[]>([])
const squads = ref<SquadRow[]>([])
const docs = ref<DocRow[]>([])
const createRef = ref<InstanceType<typeof TeamProjectCreateDialog> | null>(null)
/** 我加入的每个项目的 issue（多项目成员的跨项目汇总用；单项目时只有当前项目） */
const issueGroups = ref<ProjectIssues[]>([])

const project = computed(() => teamStore.current)
const joinedProjectCount = computed(() => issueGroups.value.length)
const multiProject = computed(() => joinedProjectCount.value > 1)
const roleLabel = computed(() => {
  if (authStore.isAdmin) return '管理员'
  if (teamStore.canManage) return '项目负责人'
  if (teamStore.isMember) return '项目成员'
  return '尚未加入该项目'
})
const myName = computed(() => authStore.displayNameOrUsername)

const settled = <T,>(r: PromiseSettledResult<T>, fallback: T): T => (r.status === 'fulfilled' ? r.value : fallback)

const loadingCount = ref(0)
let loadedFor: string | null = null

async function load() {
  loadingCount.value += 1
  try {
    await teamStore.load()
    const pid = teamStore.currentId
    const none = <T,>() => Promise.resolve([] as T[])
    // 各块互不拖累：某个接口没权限/失败不该让整页空白
    const [m, a, r, t, n, s, d, ms] = await Promise.allSettled([
      pid ? teamApi.listMembers(pid) : none<TeamMember>(),
      agentApi.list(),
      teamOpsApi.listRuntimes(),
      teamOpsApi.listTasks(),
      inboxApi.list(),
      pid ? teamOpsApi.listSquads(pid) : none<SquadRow>(),
      pid ? teamOpsApi.listDocs(pid) : none<DocRow>(),
      teamApi.listMyMemberships(),
    ])
    // 我加入的（已批准）项目：逐个取 issue，首页上跨项目汇总（P40）
    const approved = new Set(settled(ms, [] as TeamMember[]).filter(x => x.status === 'APPROVED').map(x => x.projectId))
    const joined = teamStore.projects.filter(p => approved.has(p.id))
    const others = joined.filter(p => p.id !== pid)
    const [currentList, ...otherLists] = await Promise.all([
      pid ? issueApi.list(pid).catch(() => [] as TeamIssue[]) : Promise.resolve([] as TeamIssue[]),
      ...others.map(p => issueApi.list(p.id).catch(() => [] as TeamIssue[])),
    ])
    ready.value = true
    // 加载期间用户切了项目：这批结果已过期，丢弃（切换本身会触发一次新的加载）
    if (pid !== teamStore.currentId) return
    members.value = settled(m, [])
    agents.value = settled(a, [])
    runtimes.value = settled(r, [])
    tasks.value = settled(t, [])
    issues.value = currentList
    inbox.value = settled(n, [])
    squads.value = settled(s, [])
    docs.value = settled(d, [])
    issueGroups.value = [
      ...(pid ? [{ projectId: pid, projectName: project.value?.name ?? '', issues: currentList }] : []),
      ...others.map((p, i) => ({ projectId: p.id, projectName: p.name, issues: otherLists[i] ?? [] })),
    ]
    names.ensure(currentList.flatMap(i => [i.assigneeName, i.reporter]).filter((x): x is string => Boolean(x)))
    names.ensure(docs.value.map(d => d.author))
  } finally {
    loadingCount.value -= 1
    loadedFor = teamStore.currentId
  }
}

// ── 上手清单：按角色给步骤 ──
const ONBOARD_KEY = computed(() => `hisi-onboard-hidden:${authStore.username ?? ''}`)
const onboardingHidden = ref(localStorage.getItem(ONBOARD_KEY.value) === '1')
const showOnboarding = computed({
  get: () => !onboardingHidden.value,
  set: (v: boolean) => {
    onboardingHidden.value = !v
    try {
      if (v) localStorage.removeItem(ONBOARD_KEY.value)
      else localStorage.setItem(ONBOARD_KEY.value, '1')
    } catch { /* ignore */ }
  },
})

const onboardingInput = computed<OnboardingInput>(() => {
  const me = authStore.username
  const approved = members.value.filter(m => m.status === 'APPROVED')
  return {
    isAdmin: authStore.isAdmin,
    isLead: teamStore.membership?.status === 'APPROVED' && teamStore.membership.role === 'LEAD',
    isMember: teamStore.isMember,
    hasProject: Boolean(teamStore.current),
    approvedMemberCount: approved.length,
    ownAgentCount: agents.value.filter(a => a.owner === me).length,
    usableAgentCount: agents.value.length,
    myDispatchedCount: tasks.value.filter(t => t.issueId != null)
      .filter(t => issues.value.some(i => String(i.id) === String(t.issueId) && isMyIssue(i, me))).length,
    memberRuntimeCount: runtimes.value.filter(r => r.location !== 'platform').length,
    issueCount: issues.value.length,
    myIssueCount: issues.value.filter(i => isMyIssue(i, me)).length,
    myDocCount: docs.value.filter(d => d.author === me).length,
    hasCodeLocation: Boolean(project.value?.canonicalRoot || project.value?.codehubUrl),
  }
})

const steps = computed<OnboardingStep[]>(() => buildOnboardingSteps(onboardingInput.value))
const doneCount = computed(() => steps.value.filter(s => s.done).length)
/** 清单总标题：管理员/负责人的话术是「团队跑起来」，普通成员是自己的上手进度（2026-12-16 角色复测：新人被灌创始人话术） */
const onboardingHeadline = computed(() => {
  if (steps.value.length && doneCount.value === steps.value.length) return '全部就绪，可以开始协作了。'
  const base = `照着做 ${doneCount.value}/${steps.value.length} 步`
  return (authStore.isAdmin || teamStore.membership?.role === 'LEAD') ? `${base}，团队就能跑起来。` : `${base}，你就能在团队里干起活来。`
})

/** 没完成的步骤点击：弹出新建团队项目对话框，或者跳到对应页面 */
function runStep(s: OnboardingStep) {
  if (s.open === 'create-project') {
    createRef.value?.open()
    return
  }
  if (s.to) goPath(s.to)
}

// ── 我的工作 ──
/** 我负责的未完成 issue，跨项目汇总（紧急的在前） */
const myOpen = computed(() => summarizeMyOpenIssues(issueGroups.value, authStore.username))
const unread = computed(() => inbox.value.filter(i => !i.readAt).length)
const pendingDecisions = computed(() => inbox.value.filter(i => i.type === 'DECISION_PENDING' && !i.readAt).length)
/** 进行中的智能体任务（不是 issue）：排队中 / 运行中的 */
const activeTaskRows = computed(() => activeTasks(tasks.value))
const openCount = computed(() => issues.value.filter(i => i.status !== 'done').length)
const countOf = (status: string) => issues.value.filter(i => i.status === status).length

// ── 智能体任务：名字、执行位置、取消 ──
const agentById = computed(() => new Map(agents.value.map(a => [String(a.id), a])))
const runtimeById = computed(() => new Map(runtimes.value.map(r => [String(r.id), r])))
const issueById = computed(() => {
  const m = new Map<string, TeamIssue>()
  for (const g of issueGroups.value) for (const i of g.issues) m.set(String(i.id), i)
  return m
})

function agentName(t: TaskRow): string {
  if (t.agentId == null || t.agentId === '') return '默认智能体'
  // 后端在任务行上直接给了名字（2026-12-15）；老后端没给时才去智能体列表里对
  if (t.agentName) return t.agentName
  return agentById.value.get(String(t.agentId))?.name ?? `智能体 #${t.agentId}`
}

/** 执行位置的名字；平台内置（或没绑运行时）返回 null */
function runtimeName(t: TaskRow): string | null {
  if (t.runtimeId == null || t.runtimeId === '') return null
  const hit = runtimeById.value.get(String(t.runtimeId))
  return hit && hit.location !== 'platform' ? hit.name : null
}

function taskHint(t: TaskRow): string {
  // 卡住的说法优先于排队原因：两者不会同时出现（排队中没有「阶段内没有进展」这一说），保险起见先判
  const activity = taskActivity(t)
  if (activity.level === 'stuck') return activity.text
  return queuedTaskHint(t, runtimeName(t)) || t.failureReason || (activity.level === 'ok' ? activity.text : '')
}

/** 任务对应的 issue：显示项目内序号和标题；看不到 issue 时只写编号 */
function taskIssue(t: TaskRow): { id: string; projectId: string; title: string; ref: string } | null {
  if (t.issueId == null || t.issueId === '') return null
  const hit = issueById.value.get(String(t.issueId))
  return {
    id: String(t.issueId),
    projectId: hit?.projectId ?? '',
    title: hit?.title ?? '',
    ref: hit ? `#${hit.identifier}` : `Issue #${t.issueId}`,
  }
}

async function openTaskIssue(t: TaskRow) {
  const target = taskIssue(t)
  if (!target) return
  if (target.projectId && target.projectId !== teamStore.currentId
    && teamStore.projects.some(p => p.id === target.projectId)) {
    teamStore.setCurrent(target.projectId)
  }
  teamStore.requestOpenIssue(target.id)
  goPath('/team/issues')
}

const cancelling = ref<string | null>(null)
async function cancelTask(t: TaskRow) {
  cancelling.value = t.taskId
  try {
    await teamOpsApi.cancelTask(t.taskId)
    ElMessage.success(String(t.status).toLowerCase() === 'queued' ? '已取消' : '已请求取消，等执行位置停下')
    tasks.value = await teamOpsApi.listTasks().catch(() => tasks.value)
  } catch (err: unknown) {
    notifyApiError(err, '取消失败')
  } finally {
    cancelling.value = null
  }
}

function formatTime(ts: number | string | null | undefined): string {
  if (!ts) return ''
  const n = Number(ts)
  if (!Number.isFinite(n)) return ''
  return new Date(n < 1e12 ? n * 1000 : n).toLocaleString()
}

// ── 申请建项目（普通成员；管理员直接新建）──
const requestVisible = ref(false)
const requestForm = reactive({ name: '', reason: '' })
const submittingRequest = ref(false)
const myRequests = ref<ProjectRequest[]>([])

// ── 项目设置（管理员/负责人：登记代码目录与基线分支。P0-3：此前只有管理员页有入口，LEAD 被路由守卫拦死）──
const settingsVisible = ref(false)
const settingsForm = reactive({ canonicalRoot: '', gitBranchDefault: '' })
const savingSettings = ref(false)

function openProjectSettings() {
  const p = teamStore.current
  settingsForm.canonicalRoot = p?.canonicalRoot ?? ''
  settingsForm.gitBranchDefault = p?.gitBranchDefault ?? ''
  settingsVisible.value = true
}

async function saveProjectSettings() {
  const p = teamStore.current
  if (!p) return
  savingSettings.value = true
  try {
    await teamApi.updateProject(p.id, {
      name: p.name,
      visibility: p.visibility,
      canonicalRoot: settingsForm.canonicalRoot.trim(),
      gitBranchDefault: settingsForm.gitBranchDefault.trim(),
    })
    ElMessage.success('项目设置已保存')
    settingsVisible.value = false
    await teamStore.load()
  } catch (err: unknown) {
    notifyApiError(err, '保存失败')
  } finally {
    savingSettings.value = false
  }
}

async function loadMyRequests() {
  if (authStore.isAdmin) return
  try {
    myRequests.value = await teamApi.listProjectRequests()
  } catch {
    myRequests.value = []
  }
}

function openRequest() {
  requestForm.name = ''
  requestForm.reason = ''
  requestVisible.value = true
  loadMyRequests()
}

const myPendingRequests = computed(() => myRequests.value.filter(r => r.status === 'PENDING'))

async function submitRequest() {
  const name = requestForm.name.trim()
  if (!name) {
    ElMessage.warning('请输入项目名称')
    return
  }
  submittingRequest.value = true
  try {
    await teamApi.submitProjectRequest({ name, reason: requestForm.reason.trim() })
    ElMessage.success('已提交，等待管理员审批；结果会在收件箱通知你')
    requestVisible.value = false
    await loadMyRequests()
  } catch (err: unknown) {
    // 已经提过（后端 409）等：按后端给的话提示
    notifyApiError(err, '提交失败')
  } finally {
    submittingRequest.value = false
  }
}

// ── 能力入口 ──
const CAPABILITY_GROUPS = ['insight', 'diagnose', 'change', 'automation', 'debt', 'knowledge']
const capabilityGroups = computed(() => NAV_GROUPS
  .filter(g => CAPABILITY_GROUPS.includes(g.key) && (!g.adminOnly || authStore.isAdmin))
  .map(g => ({
    key: g.key,
    label: g.label,
    hint: g.hint,
    items: g.items.filter(i => !i.adminOnly || authStore.isAdmin),
  })))

function isDisabled(item: NavItem) {
  return !appStore.availableMenus[item.menuKey]
}

/** 进功能页：置灰的（还没选分析项目）不跳转，直接把勾选抽屉打开并说明原因 */
function go(item: NavItem) {
  if (isDisabled(item)) {
    ElMessage.info('这个功能需要先勾选要分析的代码仓库')
    projectOpen.value = true
    return
  }
  goPath(item.index)
}

/** 带 ?new=1 的入口走跨页请求，URL 保持干净（页面按 fullPath 缓存） */
function goPath(to: string) {
  const [path, query] = to.split('?')
  if (query === 'new=1') {
    pendingCreate.value = path
    router.push(path)
    return
  }
  router.push(path)
}

/** 点我负责的 issue：它可能在别的项目里，先切到那个项目再打开 */
function openIssue(i: TeamIssue & { projectName?: string }) {
  if (i.projectId && i.projectId !== teamStore.currentId
    && teamStore.projects.some(p => p.id === i.projectId)) {
    teamStore.setCurrent(i.projectId)
  }
  teamStore.requestOpenIssue(i.id)
  goPath('/team/issues')
}

/** 建完团队项目：切到新项目并告诉人下一步（以前没有任何反馈） */
async function onCreated(created: { id: string; name: string }) {
  await teamStore.refresh()
  teamStore.setCurrent(created.id)
  ElMessage.success(`团队项目「${created.name}」已创建，你是项目负责人。下一步：「团队项目 → 成员管理」把同事加进来`)
  await load()
}

onMounted(load)
// 切换团队项目（侧栏切换器随时可点）→ 重新加载
watch(() => teamStore.currentId, () => {
  if (!loadingCount.value) load()
})
// 被 keep-alive 缓存时切了项目再回来：首次挂载紧跟着就会触发一次 onActivated，此时 onMounted 已在加载，不重复
onActivated(() => {
  if (!loadingCount.value && loadedFor !== teamStore.currentId) load()
})
</script>

<template>
  <div class="home" v-loading="!ready">
    <header class="home-head">
      <div class="home-hello">
        <UserAvatar :name="myName" :size="40" />
        <div class="home-hello-text">
          <h1>{{ authStore.isLoggedIn ? `你好，${myName}` : 'HiSi Dev Tool' }}</h1>
          <p class="home-sub" data-testid="home-project">
            <template v-if="!authStore.isLoggedIn">
              登录后查看你的团队项目与上手清单。
            </template>
            <template v-else-if="project">
              团队项目 <b>{{ project.name }}</b> · {{ roleLabel }}
              <template v-if="multiProject"> · 你加入了 {{ joinedProjectCount }} 个项目</template>
            </template>
            <template v-else>还没有加入团队项目——从下面的上手清单第一步开始。</template>
          </p>
        </div>
      </div>
      <div class="home-actions">
        <el-button v-if="project && teamStore.isMember" type="primary" data-testid="home-new-issue" @click="goPath('/team/issues?new=1')">
          新建 Issue
        </el-button>
        <el-button v-if="project && teamStore.canManage" data-testid="home-project-settings" @click="openProjectSettings">
          项目设置
        </el-button>
        <el-button v-if="!authStore.isAdmin" data-testid="home-request-project" @click="openRequest">申请建项目</el-button>
        <el-button :data-testid="'home-inbox'" @click="goPath('/team/inbox')">
          收件箱<span v-if="unread" class="btn-count">{{ unread }}</span>
        </el-button>
      </div>
    </header>

    <div class="home-grid">
      <!-- 上手清单：管理员 / 项目负责人 / 普通成员看到的不是同一份 -->
      <section v-if="showOnboarding && authStore.isLoggedIn" class="card ob" data-testid="onboarding">
        <div class="card-head">
          <div class="card-title">
            <h2>开始使用</h2>
            <p class="card-sub">
              {{ onboardingHeadline }}
            </p>
          </div>
          <el-progress v-if="steps.length" class="ob-progress" :percentage="Math.round((doneCount / steps.length) * 100)" :show-value="false" />
          <el-button text size="small" @click="showOnboarding = false">收起</el-button>
        </div>
        <ol class="ob-steps">
          <li
            v-for="(s, i) in steps"
            :key="s.key"
            class="ob-step"
            :class="{ done: s.done }"
            :data-step="s.key"
            :data-done="s.done ? '1' : '0'"
          >
            <span class="ob-ico" aria-hidden="true">
              <el-icon v-if="s.done"><Check /></el-icon>
              <template v-else>{{ i + 1 }}</template>
            </span>
            <div class="ob-body">
              <b>{{ s.title }}</b>
              <p>{{ s.hint }}</p>
            </div>
            <span v-if="s.done" class="ob-done">已完成</span>
            <el-button v-else size="small" type="primary" plain @click="runStep(s)">
              {{ s.action }}
            </el-button>
          </li>
        </ol>
      </section>
      <p v-else class="ob-restore">
        <el-button text size="small" @click="showOnboarding = true">显示上手清单</el-button>
      </p>

      <!-- 我的工作 -->
      <section class="card" data-testid="my-work">
        <div class="card-head">
          <div class="card-title">
            <h2>我的工作</h2>
            <p class="card-sub">指派给你的、等你拍板的、智能体正在跑的，都在这里。<template v-if="multiProject">（已汇总你加入的全部项目）</template></p>
          </div>
          <el-link type="primary" @click="goPath('/team/inbox')">全部通知</el-link>
        </div>
        <div class="stat-row">
          <el-link class="stat" title="指派给我的，或我创建且还没人认领的" @click="goPath('/team/issues')">
            <b>{{ myOpen.length }}</b><span>我负责的未完成 issue</span>
          </el-link>
          <el-link class="stat" title="收件箱里未读的通知" @click="goPath('/team/inbox')">
            <b>{{ unread }}</b><span>未读通知</span>
          </el-link>
          <el-link class="stat" title="停在人工门等决策人拍板的事项（顶栏「待确认」同源）" @click="goPath('/team/inbox')">
            <b :class="{ warn: pendingDecisions }">{{ pendingDecisions }}</b><span>等我决策</span>
          </el-link>
          <el-link class="stat" title="交给智能体后排队/运行中的任务（与你无关的团队任务也计入，口径=项目内全部在途）" @click="goPath('/team/sessions')">
            <b>{{ activeTaskRows.length }}</b><span>进行中的任务</span>
          </el-link>
        </div>
        <ul v-if="myOpen.length" class="mini-list" data-testid="my-issues">
          <li v-for="i in myOpen" :key="`${i.projectId}:${i.id}`">
            <span class="mini-hash">#{{ i.identifier }}</span>
            <el-link type="primary" class="mini-title" :title="i.title" @click="openIssue(i)">{{ i.title }}</el-link>
            <el-tag v-if="multiProject && i.projectName" size="small" effect="plain">{{ i.projectName }}</el-tag>
            <el-tag size="small" :type="statusTagType(i.status)">{{ statusLabel(i.status) }}</el-tag>
            <el-tag size="small" :type="priorityTagType(i.priority)" effect="plain">{{ priorityLabel(i.priority) }}</el-tag>
          </li>
        </ul>
        <p v-else class="empty-line">
          {{ project ? '没有指派给你的未完成 issue。' : '加入团队项目后，指派给你的 issue 会出现在这里。' }}
        </p>

        <!-- 进行中的智能体任务：排队中的写清楚为什么还没开始，可以取消（P24） -->
        <template v-if="activeTaskRows.length">
          <p class="sub-title">智能体任务</p>
          <ul class="task-list" data-testid="active-tasks">
            <li v-for="t in activeTaskRows" :key="t.taskId" class="task-row" :class="{ 'is-stuck': taskActivity(t).level === 'stuck' }">
              <div class="task-head">
                <el-tag size="small" :type="taskStatusTagType(t.status)">{{ taskStatusLabel(t.status) }}</el-tag>
                <b class="task-agent">{{ agentName(t) }}</b>
                <span v-if="t.stageLabel && t.stageLabel !== taskStatusLabel(t.status)" class="muted">阶段：{{ t.stageLabel }}</span>
                <el-tag v-if="taskActivity(t).level === 'stuck'" size="small" type="danger" effect="plain">可能卡住</el-tag>
                <el-link v-if="taskIssue(t)" type="primary" class="task-issue" :title="taskIssue(t)?.title" @click="openTaskIssue(t)">
                  {{ taskIssue(t)?.ref }}<template v-if="taskIssue(t)?.title"> {{ taskIssue(t)?.title }}</template>
                </el-link>
                <span class="spring" />
                <span class="muted">{{ formatTime(t.createdAt) }}</span>
                <el-button v-if="canCancelTask(t)" size="small" text type="danger" :loading="cancelling === t.taskId" @click="cancelTask(t)">取消</el-button>
              </div>
              <el-progress
                v-if="taskProgress(t) !== null"
                :percentage="taskProgress(t) ?? 0"
                :stroke-width="6"
              />
              <p v-if="taskHint(t)" class="task-hint">{{ taskHint(t) }}</p>
            </li>
          </ul>
        </template>
      </section>

      <!-- 团队项目概况（当前项目） -->
      <section v-if="project" class="card" data-testid="project-pulse">
        <div class="card-head">
          <div class="card-title">
            <h2>{{ project.name }}</h2>
            <p class="card-sub">这个团队项目现在的样子。</p>
          </div>
          <el-link type="primary" @click="goPath('/team/squads')">小队与文档</el-link>
        </div>
        <div class="stat-row">
          <el-link class="stat" @click="goPath('/team/issues')">
            <b>{{ openCount }}</b><span>未完成 issue</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/squads')">
            <b>{{ squads.length }}</b><span>小队</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/docs')">
            <b>{{ docs.length }}</b><span>协作文档</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/runtimes')">
            <b>{{ runtimes.filter(r => r.status === 'ONLINE').length }}</b><span>在线运行时（共 {{ runtimes.length }}）</span>
          </el-link>
        </div>
        <div v-if="issues.length" class="flow" aria-label="issue 状态分布">
          <el-link
            v-for="s in STATUSES"
            :key="s.value"
            class="flow-seg"
            :class="s.value"
            :style="{ flexGrow: Math.max(countOf(s.value), 0) }"
            :title="`${s.label} ${countOf(s.value)}`"
            :disabled="!countOf(s.value)"
            @click="goPath('/team/issues')"
          >
            <template v-if="countOf(s.value)">{{ s.label }} {{ countOf(s.value) }}</template>
          </el-link>
        </div>
        <p v-else class="empty-line">还没有 issue——从「开始使用」最后一步发起第一个。</p>
      </section>

      <!-- 能力入口：一句话说明每个功能是干什么的 -->
      <section
        v-for="g in capabilityGroups"
        :key="g.key"
        class="card cap"
        :data-group="g.key"
        data-testid="capability"
      >
        <div class="card-head">
          <div class="card-title">
            <h2>{{ g.label }}</h2>
            <p class="card-sub">{{ g.hint }}</p>
          </div>
        </div>
        <div class="cap-grid">
          <button
            v-for="item in g.items"
            :key="item.index"
            type="button"
            class="cap-card"
            :class="{ dim: isDisabled(item) }"
            :data-to="item.index"
            @click="go(item)"
          >
            <span class="cap-ico" aria-hidden="true"><el-icon><component :is="item.icon" /></el-icon></span>
            <span class="cap-text">
              <b>{{ item.title }}</b>
              <span>{{ item.hint }}</span>
            </span>
            <span v-if="isDisabled(item)" class="cap-badge">需先选分析项目</span>
          </button>
        </div>
      </section>
    </div>

    <TeamProjectCreateDialog ref="createRef" @created="onCreated" />

    <!-- 项目设置（管理员/负责人）：登记代码目录——智能体开发链在它上面干活 -->
    <el-dialog v-model="settingsVisible" title="项目设置" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <el-alert type="info" :closable="false" show-icon class="mb"
        title="代码目录是智能体读代码、写修复分支的地方（本机上的 git 仓库路径，如 C:/repos/trade-system）。不登记时，唤醒智能体后开发阶段会失败。" />
      <el-form label-position="top" @submit.prevent="saveProjectSettings">
        <el-form-item label="代码目录（git 仓库路径）">
          <el-input v-model="settingsForm.canonicalRoot" placeholder="如：C:/repos/trade-system（智能体在这里干活，需要是 git 仓库）" />
        </el-form-item>
        <el-form-item label="基线分支（留空 = master）">
          <el-input v-model="settingsForm.gitBranchDefault" placeholder="如：develop" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="settingsVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingSettings" @click="saveProjectSettings">保存</el-button>
      </template>
    </el-dialog>

    <!-- 申请建项目（普通成员）：管理员审批后才能建 -->
    <el-dialog v-model="requestVisible" title="申请建项目" width="min(480px, 100vw - 32px)" :close-on-click-modal="false">
      <el-alert type="info" :closable="false" show-icon class="mb" title="团队项目由管理员创建。写下项目名称和理由，管理员会在收件箱收到通知；通过后你会成为项目负责人。" />
      <el-form label-position="top" @submit.prevent="submitRequest">
        <el-form-item label="项目名称">
          <el-input v-model="requestForm.name" placeholder="如：交易系统" maxlength="100" />
        </el-form-item>
        <el-form-item label="理由（为什么要建这个项目）">
          <el-input v-model="requestForm.reason" type="textarea" :rows="3" placeholder="例如：网关小组 5 个人要用这个项目管 Issue 和文档" />
        </el-form-item>
      </el-form>
      <div v-if="myPendingRequests.length" class="my-requests">
        <p class="sub-title">你提交过、还在等审批的申请：</p>
        <div v-for="r in myPendingRequests" :key="String(r.id)" class="request-row">
          <b>{{ r.name }}</b>
          <el-tag size="small" :type="projectRequestTagType(r.status)">{{ projectRequestStatusLabel(r.status) }}</el-tag>
          <span class="muted">{{ formatTime(r.createdAt) }}</span>
        </div>
      </div>
      <template #footer>
        <el-button @click="requestVisible = false">取消</el-button>
        <el-button type="primary" :loading="submittingRequest" :disabled="!requestForm.name.trim()" @click="submitRequest">提交申请</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.home {
  padding: 4px 4px 32px;
  min-height: 240px;
}

/* ── 问候区 ── */
.home-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.home-hello {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.home-hello h1 {
  margin: 0;
  font-family: var(--font-display);
  font-size: var(--fs-24);
  line-height: 1.2;
}

.home-sub {
  margin: 2px 0 0;
  font-size: var(--fs-14);
  color: var(--color-text-secondary);
}

.home-sub b {
  color: var(--color-text-primary);
}

.home-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.home-actions .el-button + .el-button {
  margin-left: 0;
}

.btn-count {
  display: inline-grid;
  place-items: center;
  min-width: 18px;
  height: 18px;
  margin-left: 6px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--color-warn);
  color: #fff;
  font-size: var(--fs-12);
  font-weight: 600;
  line-height: 18px;
}

/* ── 两列布局：左列上手清单 + 我的工作；右列概况 + 能力入口 ── */
.home-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.card {
  background: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 16px 18px;
}

.card.ob,
.card[data-testid='my-work'] {
  grid-column: 1;
}

.ob-restore {
  grid-column: 1;
  margin: 0 0 4px;
}

.card-head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}

.card-title {
  flex: 1;
  min-width: 0;
}

.card-head h2 {
  margin: 0;
  font-size: var(--fs-17);
  line-height: 1.3;
}

.card-sub {
  margin: 2px 0 0;
  font-size: var(--fs-12);
  line-height: 1.5;
  color: var(--color-text-muted);
}

/* ── 上手清单 ── */
.ob-progress {
  width: 140px;
  margin-top: 8px;
  flex: none;
}

.ob-steps {
  margin: 0;
  padding: 0;
  list-style: none;
}

.ob-step {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 10px 0;
  border-top: 1px solid var(--color-border);
}

.ob-ico {
  display: grid;
  place-items: center;
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--color-accent);
  color: #fff;
  font-size: var(--fs-12);
  font-weight: 600;
}

.ob-step.done .ob-ico {
  background: var(--color-success);
}

.ob-body {
  flex: 1;
  min-width: 0;
}

.ob-body b {
  font-size: var(--fs-14);
}

.ob-step.done .ob-body b {
  color: var(--color-text-muted);
  text-decoration: line-through;
}

.ob-body p {
  margin: 2px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-secondary);
}

.ob-done {
  flex: none;
  padding: 0 8px;
  border-radius: 9px;
  background: var(--color-success-soft);
  color: var(--color-success);
  font-size: var(--fs-12);
  line-height: 20px;
}

.ob-step .el-button {
  flex: none;
  margin-top: 2px;
}

/* ── 指标行 ── */
.stat-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.stat {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
  color: var(--color-text-primary);
  font: inherit;
  text-align: left;
  transition: border-color var(--dur), background-color var(--dur);
}

.stat:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-2);
}

.stat b {
  font-size: var(--fs-24);
  line-height: 1.1;
}

.stat b.warn {
  color: var(--color-warn);
}

.stat span {
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.mini-list {
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
}

.mini-list li {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 0;
  border-top: 1px solid var(--color-border);
}

.mini-hash {
  flex: none;
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.mini-title {
  flex: 1;
  min-width: 0;
  justify-content: flex-start;
}

.mini-title :deep(.el-link__inner) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--fs-14);
}

.empty-line {
  margin: 12px 0 0;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

/* ── 智能体任务 ── */
.sub-title {
  margin: 14px 0 6px;
  font-size: var(--fs-12);
  font-weight: 600;
  color: var(--color-text-muted);
}

.task-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.task-row {
  padding: 8px 10px;
  margin-bottom: 6px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
}

/* 可能卡住的任务（最终轮 #12）：描一圈警示色 */
.task-row.is-stuck {
  border-color: var(--el-color-warning);
}

.task-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}

.task-agent {
  font-size: var(--fs-14);
}

.task-issue {
  min-width: 0;
  justify-content: flex-start;
  font-size: var(--fs-12);
}

.task-issue :deep(.el-link__inner) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 260px;
}

.task-hint {
  margin: 4px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.spring {
  flex: 1;
}

.muted {
  font-size: 12px;
  color: var(--color-text-muted);
}

.mb {
  margin-bottom: 12px;
}

.my-requests {
  margin-top: 4px;
}

.request-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-top: 1px solid var(--color-border);
}

/* ── 状态分布条 ── */
.flow {
  display: flex;
  gap: 2px;
  margin-top: 12px;
  min-height: 22px;
}

.flow-seg {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 0;
  padding: 0 8px;
  border-radius: 4px;
  overflow: hidden;
  white-space: nowrap;
  font-size: var(--fs-12);
  font-weight: 600;
  color: #fff;
  --el-link-text-color: #fff;
  --el-link-hover-text-color: #fff;
}

.flow-seg.backlog { background: var(--color-icon); }
.flow-seg.todo { background: var(--color-danger); }
.flow-seg.in_progress { background: var(--color-accent); }
.flow-seg.in_review { background: var(--color-warn); }
.flow-seg.done { background: var(--color-success); }

/* ── 能力入口 ── */
.cap-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.cap-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  font: inherit;
  text-align: left;
  cursor: pointer;
  min-width: 0;
  transition: border-color var(--dur), background-color var(--dur), transform var(--dur);
}

.cap-card:hover {
  border-color: var(--color-accent);
  background: var(--color-accent-light);
}

.cap-card:active {
  transform: translateY(1px);
}

.cap-card.dim {
  cursor: pointer;
}

.cap-ico {
  display: grid;
  place-items: center;
  flex: none;
  width: 28px;
  height: 28px;
  border-radius: 7px;
  background: var(--color-surface-2);
  color: var(--color-icon);
  font-size: 15px;
}

.cap-card:hover .cap-ico {
  background: var(--color-surface);
  color: var(--color-accent-hover);
}

.cap-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.cap-text b {
  font-size: var(--fs-14);
  line-height: 1.3;
}

.cap-text > span {
  font-size: var(--fs-12);
  line-height: 1.5;
  color: var(--color-text-muted);
}

.cap-badge {
  flex: none;
  margin-left: auto;
  padding: 0 6px;
  border-radius: 9px;
  background: var(--color-warn-soft);
  color: var(--color-warn);
  font-size: var(--fs-12);
  line-height: 18px;
}

@media (max-width: 1100px) {
  .home-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 720px) {
  .stat-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .cap-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .home {
    padding: 0 0 24px;
  }

  .card {
    padding: 14px 12px;
  }
}
</style>
