import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAppStore } from '@/stores/app'

const routes: RouteRecordRaw[] = [
  {
    // 登录后的落地页是「首页总览」（上手清单 / 我的工作 / 能力入口），不再是技术债清零表
    path: '/',
    redirect: '/home'
  },
  {
    path: '/home',
    name: 'Home',
    component: () => import('@/views/team/HomeView.vue'),
    meta: { title: '首页' }
  },
  {
    // 邀请激活（匿名可达，v7.0 M1 邀请制）：?token= 一次性令牌
    path: '/activate',
    name: 'Activate',
    component: () => import('@/views/auth/ActivateView.vue'),
    meta: { title: '接受邀请' }
  },
  {
    path: '/workbench',
    name: 'Workbench',
    component: () => import('@/views/workbench/WorkbenchView.vue'),
    meta: { title: '清零工作台' }
  },
  {
    path: '/apm-debug',
    name: 'ApmDebug',
    component: () => import('@/views/apm-debug/ApmDebugView.vue'),
    meta: { title: 'APM 调试' }
  },
  {
    path: '/log-analysis',
    name: 'LogAnalysis',
    component: () => import('@/views/log-analysis/LogQuery.vue'),
    meta: {
      title: '日志分析'
    }
  },
  {
    path: '/log-analysis/report/:id',
    name: 'ReportDetail',
    component: () => import('@/views/log-analysis/ReportDetail.vue'),
    meta: {
      title: '报告详情'
    }
  },
  {
    path: '/prompt-config',
    name: 'PromptConfig',
    component: () => import('@/views/prompt-config/PromptConfig.vue'),
    meta: {
      title: '提示词'
    }
  },
  {
    path: '/glossary',
    name: 'Glossary',
    component: () => import('@/views/glossary/GlossaryView.vue'),
    meta: {
      title: '术语库'
    }
  },
  {
    path: '/call-chain',
    redirect: '/knowledge-graph?tab=methodRef'
  },
  {
    path: '/call-chain/uri-chain',
    redirect: '/knowledge-graph?tab=methodRef'
  },
  {
    path: '/call-chain/method-reference',
    redirect: '/knowledge-graph?tab=methodRef'
  },
  {
    path: '/call-chain/chain',
    redirect: '/knowledge-graph?tab=methodRef'
  },
  {
    path: '/knowledge-graph',
    name: 'KnowledgeGraph',
    component: () => import('@/views/knowledge-graph/KnowledgeGraphView.vue'),
    meta: {
      title: '代码图谱',
      fullBleed: true
    }
  },
  {
    path: '/architecture',
    name: 'ArchitectureDiagnosis',
    component: () => import('@/views/architecture-diagnosis/ArchitectureDiagnosisView.vue'),
    meta: {
      title: '架构诊断'
    }
  },
  {
    path: '/project',
    name: 'Project',
    component: () => import('@/views/project/ProjectList.vue'),
    meta: {
      title: '分析项目'
    }
  },
  {
    path: '/skill-market',
    name: 'SkillMarket',
    component: () => import('@/views/skill-market/SkillMarket.vue'),
    meta: {
      title: '技能市场'
    }
  },
  {
    path: '/kg-skills-kit',
    name: 'KgSkillsKit',
    component: () => import('@/views/kg-skills-kit/KgSkillsKit.vue'),
    meta: {
      title: 'KG 套件'
    }
  },
  {
    path: '/ram',
    name: 'RamSessions',
    component: () => import('@/views/ram/SessionListPage.vue'),
    meta: { title: '需求分析' }
  },
  {
    path: '/ram/status',
    name: 'StatusSessions',
    component: () => import('@/views/ram/StatusSessionListPage.vue'),
    meta: { title: '项目现状分析' }
  },
  {
    path: '/ram/new',
    name: 'RamInput',
    component: () => import('@/views/ram/InputPage.vue'),
    // v7 拍板①（2026-12-17）：发起分析 = 管理员/负责人/成员均可（后端 AdminOnlyInterceptor 已放行 POST /api/ram/**）；
    // 此处不再挂 requiresAdmin——具体数据归属由控制器按项目裁决
    meta: { title: '新建需求分析' }
  },
  {
    path: '/ram/status/new',
    name: 'RamStatusInput',
    component: () => import('@/views/ram/StatusInputPage.vue'),
    meta: { title: '新建项目现状分析' }
  },
  {
    path: '/ram/draft/:sid',
    name: 'RamDraft',
    component: () => import('@/views/ram/DraftPage.vue'),
    meta: { title: 'RAM 草稿' }
  },
  {
    path: '/ram/status/:sid',
    name: 'RamStatus',
    component: () => import('@/views/ram/StatusPage.vue'),
    meta: { title: '项目现状分析' }
  },
  {
    path: '/ram/phase2/:sid',
    name: 'RamPhase2',
    component: () => import('@/views/ram/Phase2Page.vue'),
    meta: { title: '精确位置分析' }
  },
  {
    path: '/ram/graph/:sid',
    name: 'RamGraph',
    component: () => import('@/views/ram/GraphPreviewPage.vue'),
    meta: { title: 'RAM 影响图谱' }
  },
  {
    path: '/ram/chat',
    name: 'RamChat',
    component: () => import('@/views/ram/RamChatView.vue'),
    meta: { title: '会话' }
  },
  {
    path: '/ram/chat/:sid',
    name: 'RamChatSession',
    component: () => import('@/views/ram/RamChatView.vue'),
    meta: { title: '会话' }
  },
  {
    path: '/merge-analysis',
    name: 'MergeAnalysisSessions',
    component: () => import('@/views/merge-analysis/SessionListPage.vue'),
    meta: { title: '合入分析' }
  },
  {
    path: '/merge-analysis/new',
    name: 'MergeAnalysisInput',
    component: () => import('@/views/merge-analysis/InputPage.vue'),
    meta: { title: '新建合入分析' }
  },
  {
    path: '/merge-analysis/diff',
    name: 'MergeAnalysisDiff',
    component: () => import('@/views/merge-analysis/DiffPreviewPage.vue'),
    meta: { title: 'Diff 预览' }
  },
  {
    path: '/merge-analysis/result',
    name: 'MergeAnalysisResult',
    component: () => import('@/views/merge-analysis/AnalysisPage.vue'),
    meta: { title: '影响分析结果' }
  },
  {
    path: '/fix/chat',
    name: 'FixChat',
    component: () => import('@/views/fix/FixChatView.vue'),
    meta: { title: '异常修复' }
  },
  {
    path: '/fix/chat/:sid',
    name: 'FixChatSession',
    component: () => import('@/views/fix/FixChatView.vue'),
    meta: { title: '异常修复' }
  },
  {
    path: '/settings',
    name: 'Settings',
    component: () => import('@/views/settings/SettingsView.vue'),
    meta: {
      title: '系统设置'
    }
  },
  {
    path: '/admin/users',
    name: 'UserManagement',
    component: () => import('@/views/admin/UserManagement.vue'),
    meta: {
      title: '成员账号',
      requiresAdmin: true
    }
  },
  {
    // 工具审批（Piora 内核借鉴 P4）：ask/review 门禁拦下的写/执行类工具调用，管理员批准/驳回
    path: '/admin/tool-approvals',
    name: 'ToolApprovals',
    component: () => import('@/views/admin/ToolApprovalsView.vue'),
    meta: {
      title: '工具审批',
      requiresAdmin: true
    }
  },
  {
    // 计划审批（Piora 内核借鉴 E1/E2）：智能体提交的可审实施方案，管理员批准/驳回
    path: '/admin/plans',
    name: 'Plans',
    component: () => import('@/views/admin/PlansView.vue'),
    meta: {
      title: '计划审批',
      requiresAdmin: true
    }
  },
  {
    // 团队项目注册表：全员可达（按可见性过滤），成员管理由后端按角色裁决
    path: '/admin/projects',
    name: 'TeamProjects',
    component: () => import('@/views/admin/TeamProjects.vue'),
    meta: {
      title: '团队项目'
    }
  },
  {
    // issue 列表（v7.0 M1.3）：页内选项目
    path: '/team/issues',
    name: 'IssueList',
    component: () => import('@/views/team/IssueList.vue'),
    meta: {
      title: 'Issues'
    }
  },
  {
    // P0-2 轮 P1：/issues 是直觉地址，重定向到真正的 Issues 页（404 页会渲染顶栏，纯导航检查会假通过）
    path: '/issues',
    redirect: '/team/issues',
  },
  {
    // 技术债看板（v7.0 M1.7）：KPI 头 + 全局 debt 列表
    path: '/team/debt-board',
    name: 'DebtBoard',
    component: () => import('@/views/team/DebtBoard.vue'),
    meta: {
      title: '技术债看板'
    }
  },
  {
    // 智能体（v7.0 M2.2）：agent 配置列表
    path: '/team/agents',
    name: 'Agents',
    component: () => import('@/views/team/AgentsView.vue'),
    meta: {
      title: '智能体'
    }
  },
  {
    // 站内收件箱（v7.0 M1.8）：四类事件 + @提及
    path: '/team/inbox',
    name: 'Inbox',
    component: () => import('@/views/team/InboxView.vue'),
    meta: {
      title: '收件箱'
    }
  },
  {
    // 运行时管理（v7.0 会话页补齐）：列表/轮换/吊销 + 成员机注册指引
    path: '/team/runtimes',
    name: 'Runtimes',
    component: () => import('@/views/team/RuntimeView.vue'),
    meta: { title: '运行时' }
  },
  {
    // 统一会话页（v7.0 M4.2 补齐）：会话列表 + 任务转录时间线
    path: '/team/sessions',
    name: 'Sessions',
    component: () => import('@/views/team/SessionsView.vue'),
    meta: { title: '任务' }
  },
  {
    // 用量看板（v7.0 M2.4/M4.3 补齐）：summary + 按天趋势
    path: '/team/usage',
    name: 'Usage',
    component: () => import('@/views/team/UsageView.vue'),
    meta: { title: '用量看板' }
  },
  {
    // 定时自动化（v7.0 M2.5 补齐）
    path: '/team/schedules',
    name: 'Schedules',
    component: () => import('@/views/team/SchedulesView.vue'),
    meta: { title: '定时自动化' }
  },
  {
    // 插件管理（v7.0 M5.5 补齐）
    path: '/team/plugins',
    name: 'Plugins',
    component: () => import('@/views/team/PluginsView.vue'),
    meta: { title: '插件' }
  },
  {
    // 团队技能库（v7.0 M4.1 补齐）
    path: '/team/skills',
    name: 'TeamSkills',
    component: () => import('@/views/team/SkillsView.vue'),
    meta: { title: '团队技能库' }
  },
  {
    // 小队（v7.0 M5.3 补齐）
    path: '/team/squads',
    name: 'Squads',
    component: () => import('@/views/team/SquadsView.vue'),
    meta: { title: '小队' }
  },
  {
    // 协作文档（v7.0 M5.4 补齐）
    path: '/team/docs',
    name: 'TeamDocs',
    component: () => import('@/views/team/DocsView.vue'),
    meta: { title: '协作文档' }
  },
  {
    // 席位配额（v7.0 M5.6 补齐）
    path: '/team/seats',
    name: 'Seats',
    component: () => import('@/views/team/SeatsView.vue'),
    meta: { title: '席位配额' }
  },
  {
    // 多工作区（v7.0 M5.8 补齐）
    path: '/team/workspaces',
    name: 'Workspaces',
    component: () => import('@/views/team/WorkspacesView.vue'),
    meta: { title: '工作区' }
  },
  {
    // CodeHub webhook 配置（v7.0 M2.6 补齐）
    path: '/team/webhooks',
    name: 'Webhooks',
    component: () => import('@/views/team/WebhookView.vue'),
    meta: { title: 'Webhook' }
  },
  {
    // 403 兜底页（P8 修复 2026-12-22）：成员碰仅管理员的页面落这里，替代以前的静默跳首页
    path: '/forbidden',
    name: 'Forbidden',
    component: () => import('@/views/ForbiddenView.vue'),
    meta: { title: '无权访问' }
  },
  {
    // 兜底 404：必须是最后一条。没登记的地址以前是一片空白，现在给出说明和「回到首页」
    path: '/:pathMatch(.*)*',
    name: 'NotFound',
    component: () => import('@/views/NotFoundView.vue'),
    meta: { title: '页面不存在' }
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes
})

router.beforeEach(async (to, _from, next) => {
  // Set document title
  const title = to.meta.title as string
  if (title) {
    document.title = `${title} - HiSi Dev Tool`
  }

  // Admin route guard
  if (to.meta.requiresAdmin) {
    const { useAuthStore } = await import('@/stores/auth')
    const authStore = useAuthStore()
    if (!authStore.initialized) {
      await authStore.init()
    }
    if (!authStore.isAdmin) {
      // P8 修复（2026-12-22）：不再静默跳首页——落到 /forbidden，说明原因和原地址
      return next({ path: '/forbidden', query: { from: to.fullPath } })
    }
  }

  // Load config on first navigation
  const appStore = useAppStore()
  if (!appStore.projectDir && !appStore.configLoading) {
    await appStore.loadProjectDir()
    // Check if there was an error loading config
    if (appStore.configError) {
      console.error('Failed to load project configuration:', appStore.configError)
      // Still proceed - user can try to configure manually
    }
  }

  // Check menu availability
  const menuAvailability = appStore.availableMenus

  if (to.path.startsWith('/knowledge-graph') && !menuAvailability['knowledge-graph']) {
    ElMessage.warning('请先在「分析项目」页选择要分析的项目')
    return next('/project')
  }

  if (to.path.startsWith('/architecture') && !menuAvailability['architecture-diagnosis']) {
    ElMessage.warning('请先在「分析项目」页选择要分析的项目')
    return next('/project')
  }

  if (to.path.startsWith('/ram') && !menuAvailability['ram']) {
    ElMessage.warning('请先在「分析项目」页选择要分析的项目')
    return next('/project')
  }

  next()
})

export default router