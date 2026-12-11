<script setup lang="ts">
import { computed, onActivated, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Check } from '@element-plus/icons-vue'
import { agentApi, type AgentItem } from '@/api/agent'
import { inboxApi, type InboxItem } from '@/api/inbox'
import { issueApi, type TeamIssue } from '@/api/issue'
import { teamApi, type TeamMember } from '@/api/team'
import { teamOpsApi, type DocRow, type RuntimeRow, type SquadRow, type TaskRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import { useAppStore } from '@/stores/app'
import { useTeamStore } from '@/stores/team'
import { useShell } from '@/composables/useShell'
import { NAV_GROUPS, type NavItem } from '@/components/layout/nav'
import UserAvatar from '@/components/team/UserAvatar.vue'
import TeamProjectCreateDialog from '@/components/team/TeamProjectCreateDialog.vue'

/**
 * 首页总览（v7.0 体验补全）：登录后的落地页。回答三个问题——
 * ① 我是第一次用，该从哪开始？（上手清单，按真实数据判断哪步没做）
 * ② 有什么等我处理？（我负责的 issue / 未读 / 等我决策 / 进行中的任务）
 * ③ 这个平台能干什么？（按导航分组的能力入口卡片，每张一句话）
 * 取代原先一登录就落到技术债清零表（243 条 P0）的体验。
 */
const router = useRouter()
const authStore = useAuthStore()
const appStore = useAppStore()
const teamStore = useTeamStore()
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

const project = computed(() => teamStore.current)
const roleLabel = computed(() => {
  if (authStore.isAdmin) return '管理员'
  if (teamStore.canManage) return '项目负责人'
  if (teamStore.isMember) return '项目成员'
  return '尚未加入该项目'
})

const STATUSES = [
  { value: 'backlog', label: '待规划' },
  { value: 'todo', label: '待办' },
  { value: 'in_progress', label: '进行中' },
  { value: 'in_review', label: '评审中' },
  { value: 'done', label: '已完成' },
]
const PRIORITY: Record<string, string> = { low: '低', medium: '中', high: '高', urgent: '紧急' }
const STATUS_TAG: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  done: 'success', in_progress: 'primary', in_review: 'warning', backlog: 'info', todo: 'danger',
}
const PRIO_TAG: Record<string, 'success' | 'warning' | 'danger' | 'info'> = {
  urgent: 'danger', high: 'warning', medium: 'info', low: 'success',
}
const statusText = (s: string) => STATUSES.find(x => x.value === s)?.label ?? s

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
    const [m, a, r, t, i, n, s, d] = await Promise.allSettled([
      pid ? teamApi.listMembers(pid) : none<TeamMember>(),
      agentApi.list(),
      teamOpsApi.listRuntimes(),
      teamOpsApi.listTasks(),
      pid ? issueApi.list(pid) : none<TeamIssue>(),
      inboxApi.list(),
      pid ? teamOpsApi.listSquads(pid) : none<SquadRow>(),
      pid ? teamOpsApi.listDocs(pid) : none<DocRow>(),
    ])
    ready.value = true
    // 加载期间用户切了项目：这批结果已过期，丢弃（切换本身会触发一次新的加载）
    if (pid !== teamStore.currentId) return
    members.value = settled(m, [])
    agents.value = settled(a, [])
    runtimes.value = settled(r, [])
    tasks.value = settled(t, [])
    issues.value = settled(i, [])
    inbox.value = settled(n, [])
    squads.value = settled(s, [])
    docs.value = settled(d, [])
  } finally {
    loadingCount.value -= 1
    loadedFor = teamStore.currentId
  }
}

// ── 上手清单 ──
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

const memberRuntimes = computed(() => runtimes.value.filter(r => r.location !== 'platform'))

interface Step {
  key: string
  title: string
  hint: string
  done: boolean
  action: string
  to?: string
  run?: () => void
}

const steps = computed<Step[]>(() => {
  const admin = authStore.isAdmin
  const approved = members.value.filter(m => m.status === 'APPROVED')
  return [
    {
      key: 'project',
      title: admin ? '建一个团队项目' : '加入一个团队项目',
      // 成员不用自己建项目：说清楚「加入之后能得到什么」就够了
      hint: admin
        ? '团队项目管人、issue 和协作，成员、小队、文档都挂在它下面；和顶栏的「分析项目」（代码仓库）是两回事。'
        : '指派给你的 issue、小队、文档都在团队项目里；和顶栏的「分析项目」（代码仓库）是两回事。',
      done: !!teamStore.current && (admin || teamStore.isMember),
      action: admin ? '新建团队项目' : '去申请加入',
      to: admin ? undefined : '/admin/projects',
      run: admin ? () => createRef.value?.open() : undefined,
    },
    {
      key: 'members',
      title: admin ? '把同事加进项目' : '项目里有同事',
      hint: admin
        ? '同事还没账号就先在「成员账号」建号，把邀请链接发给对方；再到「团队项目 → 成员管理」任命，或批准对方的加入申请。'
        : '项目负责人或管理员在「团队项目 → 成员管理」里把同事加进来，这一步不用你操作。',
      done: approved.length >= 2 || (!admin && teamStore.isMember),
      action: '管理项目成员',
      to: '/admin/projects',
    },
    {
      key: 'agents',
      title: '配置一个智能体',
      hint: '智能体 = 模型 + 指令 + 技能 + 执行位置。配好之后，issue 才能交给它去做。',
      done: agents.value.length > 0,
      action: '去配置',
      to: '/team/agents?new=1',
    },
    {
      key: 'runtime',
      title: '让成员的电脑接入运行时',
      hint: '运行时是成员电脑上替智能体执行任务的程序。平台内置运行时已可用；要用自己的电脑，到「运行时」按注册指引操作。',
      done: memberRuntimes.value.length > 0,
      action: '查看注册指引',
      to: '/team/runtimes',
    },
    {
      key: 'issues',
      title: '发起第一个 Issue',
      hint: '在 Issues 里建单并指派给成员；存量问题可以从技术债看板一键派发成 issue。',
      done: issues.value.length > 0,
      action: '去建单',
      to: '/team/issues?new=1',
    },
  ]
})
const doneCount = computed(() => steps.value.filter(s => s.done).length)

// ── 我的工作 ──
function isMine(i: TeamIssue) {
  if (i.assigneeName) return i.assigneeName === authStore.username
  return !i.assigneeId && i.reporter === authStore.username
}
const myOpen = computed(() => issues.value.filter(i => isMine(i) && i.status !== 'done')
  .sort((a, b) => Number(b.priority === 'urgent') - Number(a.priority === 'urgent')))
const unread = computed(() => inbox.value.filter(i => !i.readAt).length)
const pendingDecisions = computed(() => inbox.value.filter(i => i.type === 'DECISION_PENDING' && !i.readAt).length)
const runningTasks = computed(() => tasks.value.filter(t => ['running', 'queued', 'dispatched'].includes(String(t.status).toLowerCase())))
const openCount = computed(() => issues.value.filter(i => i.status !== 'done').length)
const countOf = (status: string) => issues.value.filter(i => i.status === status).length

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

function openIssue(i: TeamIssue) {
  teamStore.requestOpenIssue(i.id)
  goPath('/team/issues')
}

async function onCreated() {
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
        <UserAvatar :name="authStore.username ?? ''" :size="40" />
        <div class="home-hello-text">
          <h1>你好，{{ authStore.username }}</h1>
          <p class="home-sub" data-testid="home-project">
            <template v-if="project">
              团队项目 <b>{{ project.name }}</b> · {{ roleLabel }}
            </template>
            <template v-else>还没有加入团队项目——从下面的上手清单第一步开始。</template>
          </p>
        </div>
      </div>
      <div class="home-actions">
        <el-button v-if="project && teamStore.isMember" type="primary" data-testid="home-new-issue" @click="goPath('/team/issues?new=1')">
          新建 Issue
        </el-button>
        <el-button :data-testid="'home-inbox'" @click="goPath('/team/inbox')">
          收件箱<span v-if="unread" class="btn-count">{{ unread }}</span>
        </el-button>
      </div>
    </header>

    <div class="home-grid">
      <!-- 上手清单 -->
      <section v-if="showOnboarding" class="card ob" data-testid="onboarding">
        <div class="card-head">
          <div class="card-title">
            <h2>开始使用</h2>
            <p class="card-sub">
              {{ doneCount === steps.length ? '全部就绪，可以开始协作了。' : `照着做 ${doneCount}/${steps.length} 步，团队就能跑起来。` }}
            </p>
          </div>
          <el-progress class="ob-progress" :percentage="Math.round((doneCount / steps.length) * 100)" :show-value="false" />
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
            <el-button v-else size="small" type="primary" plain @click="s.run ? s.run() : s.to && goPath(s.to)">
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
            <p class="card-sub">指派给你的、等你拍板的、正在跑的，都在这里。</p>
          </div>
          <el-link type="primary" @click="goPath('/team/inbox')">全部通知</el-link>
        </div>
        <div class="stat-row">
          <el-link class="stat" @click="goPath('/team/issues')">
            <b>{{ myOpen.length }}</b><span>我负责的未完成 issue</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/inbox')">
            <b>{{ unread }}</b><span>未读通知</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/inbox')">
            <b :class="{ warn: pendingDecisions }">{{ pendingDecisions }}</b><span>等我决策</span>
          </el-link>
          <el-link class="stat" @click="goPath('/team/sessions')">
            <b>{{ runningTasks.length }}</b><span>进行中的任务</span>
          </el-link>
        </div>
        <ul v-if="myOpen.length" class="mini-list" data-testid="my-issues">
          <li v-for="i in myOpen.slice(0, 6)" :key="String(i.id)">
            <span class="mini-hash">#{{ i.identifier }}</span>
            <el-link type="primary" class="mini-title" :title="i.title" @click="openIssue(i)">{{ i.title }}</el-link>
            <el-tag size="small" :type="STATUS_TAG[i.status] ?? 'info'">{{ statusText(i.status) }}</el-tag>
            <el-tag size="small" :type="PRIO_TAG[i.priority] ?? 'info'" effect="plain">{{ PRIORITY[i.priority] ?? i.priority }}</el-tag>
          </li>
        </ul>
        <p v-else class="empty-line">
          {{ project ? '没有指派给你的未完成 issue。' : '加入团队项目后，指派给你的 issue 会出现在这里。' }}
        </p>
      </section>

      <!-- 团队项目概况 -->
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
