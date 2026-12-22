import type { Component } from 'vue'
import {
  Avatar, Bell, Box, ChatDotRound, ChatLineSquare, CircleCheck, Collection, Connection, Cpu,
  DataAnalysis, DataBoard, DataLine, Document, DocumentChecked, EditPen, Files, FirstAidKit, Folder, FolderOpened,
  Grid, HomeFilled, Histogram, Key, Link, MagicStick, Memo, Monitor, Notebook, Odometer,
  Operation, PieChart, Postcard, Reading, Setting, Shop, Switch, Tickets, Timer, Tools,
  TrendCharts, User, UserFilled,
} from '@element-plus/icons-vue'
import type { useAppStore } from '@/stores/app'

/** 菜单 key 与 stores/app.ts 的 availableMenus 对齐 */
export type MenuKey = keyof ReturnType<typeof useAppStore>['availableMenus']

export interface NavItem {
  /** 路由路径 */
  index: string
  /** 侧栏标签 */
  title: string
  icon: Component
  /** 一句话说明这个页面是干什么的（悬停提示 / 命令面板） */
  hint: string
  /** 对应 availableMenus 的 key：为 false 时置灰（如未选分析项目） */
  menuKey: MenuKey
  /** 仅管理员可见（成员看不到，而不是看到点了 403） */
  adminOnly?: boolean
  /** 自定义「当前是否在这个项下」的判定（/ram 家族 5 个页面分属 3 个导航项） */
  match?: (path: string) => boolean
  /** 只在命令面板里用来匹配的别名（改过名的地方留下旧名字，照旧名字搜得到）；界面上不展示 */
  aliases?: string
}

export interface NavGroup {
  key: string
  label: string
  icon: Component
  hint: string
  adminOnly?: boolean
  items: NavItem[]
}

/** 首页：总览（上手清单 / 我的工作 / 团队项目概况 / 能力入口） */
export const HOME_ITEM: NavItem = {
  index: '/home',
  title: '首页',
  icon: HomeFilled,
  hint: '总览：上手清单、我的工作、团队项目概况',
  menuKey: 'workbench',
}

/**
 * 侧栏与命令面板共用的导航模型（单一事实源，v7.0 体验补全）。
 * 两级结构：一级是 8 个分组，点开才看二级——首屏不再平铺 30 多项。
 * 「项目洞察 / 问题诊断 / 变更评估」沿用 V3 拍板的三个分析组；原先塞了 17 项的
 * 「平台管理」拆成 知识与技能（全员只读）+ 管理后台（仅管理员）。
 *
 * 叫法（一个功能一个名字，页面标题 router/index.ts 的 meta.title 跟这里保持一致）：
 * 智能体（不写 Agent）/ 会话（和内置智能体的分析对话）/ 任务（智能体任务，不写运行、执行记录）/
 * Issue（导航保留 Issues）/ 代码仓库 / 收件箱 / 代码图谱 / 日志分析 / 项目现状分析。
 */
export const NAV_GROUPS: NavGroup[] = [
  {
    key: 'collab',
    label: '协作',
    icon: ChatLineSquare,
    hint: '团队日常协作：Issue、小队、文档、通知、项目与成员',
    items: [
      { index: '/team/issues', title: 'Issues', icon: Tickets, menuKey: 'workbench', hint: '团队的 Issue 与技术债：建单、指派、流转、评论' },
      { index: '/team/squads', title: '小队', icon: UserFilled, menuKey: 'squads', hint: '把项目成员编成小队，按小队认领和过滤 Issue' },
      { index: '/team/docs', title: '协作文档', icon: Notebook, menuKey: 'docs', hint: '项目共享文档，写 @#12 可引用 Issue' },
      { index: '/team/inbox', title: '收件箱', icon: Bell, menuKey: 'workbench', hint: '指派、待你决策、任务失败与 @提及的通知' },
      { index: '/admin/projects', title: '团队项目', icon: FolderOpened, menuKey: 'project-management', hint: '团队项目及成员管理；成员在这里申请加入项目' },
    ],
  },
  {
    key: 'automation',
    label: '智能体与自动化',
    icon: Cpu,
    hint: '让智能体替团队干活：配置、执行位置、任务、定时任务',
    items: [
      { index: '/team/agents', title: '智能体', icon: Avatar, menuKey: 'workbench', hint: '配置智能体：指令、模型、执行位置、技能与插件' },
      { index: '/ram/chat', title: '会话', icon: ChatDotRound, menuKey: 'ram-chat', hint: '和内置智能体对话，做分析、修复', match: p => p.startsWith('/ram/chat'), aliases: 'agent 对话 聊天' },
      { index: '/team/runtimes', title: '运行时', icon: Monitor, menuKey: 'runtimes', hint: '成员电脑上替智能体执行任务的程序：注册、心跳、令牌' },
      { index: '/team/sessions', title: '任务', icon: Memo, menuKey: 'sessions', hint: '每一个智能体任务的完整对话与产出', aliases: '任务会话 运行记录 执行记录' },
      { index: '/team/schedules', title: '定时自动化', icon: Timer, menuKey: 'schedules', hint: '按时间自动发起分析、建图或修复', adminOnly: true },
    ],
  },
  {
    key: 'debt',
    label: '技术债',
    icon: TrendCharts,
    hint: '技术债的发现、跟踪与清零',
    items: [
      { index: '/workbench', title: '清零工作台', icon: Odometer, menuKey: 'workbench', hint: '跨项目技术债待办与自动修复流水线' },
      { index: '/team/debt-board', title: '技术债看板', icon: DataLine, menuKey: 'workbench', hint: '技术债余额、清零进度与派发' },
    ],
  },
  {
    key: 'insight',
    label: '项目洞察',
    icon: DataBoard,
    hint: '看清代码：代码仓库、现状、架构、图谱',
    items: [
      { index: '/project', title: '分析项目', icon: Folder, menuKey: 'project-management', hint: '选择要分析的代码仓库（可整组勾选）；图谱、诊断、评估的数据范围' },
      { index: '/ram/status', title: '项目现状分析', icon: Histogram, menuKey: 'ram-status', hint: '用智能体梳理项目现状', match: p => p.startsWith('/ram/status'), aliases: '项目现状' },
      { index: '/architecture', title: '架构诊断', icon: Connection, menuKey: 'architecture-diagnosis', hint: '架构规则体检与 AI 深度分析' },
      { index: '/knowledge-graph', title: '代码图谱', icon: DataAnalysis, menuKey: 'knowledge-graph', hint: '代码图谱：类、方法、调用链与跨服务依赖', aliases: '知识图谱 知识图谱分析' },
    ],
  },
  {
    key: 'diagnose',
    label: '问题诊断',
    icon: FirstAidKit,
    hint: '出了问题来这里：日志分析、APM 调试',
    items: [
      // 旧名字「日志检索」留在别名里：提示语改写（bbf46ae）之前它是靠提示语里的字搜到的
      { index: '/log-analysis', title: '日志分析', icon: Document, menuKey: 'log-analysis', hint: '在这里检索日志、看根因分析', aliases: 'log 日志检索' },
      { index: '/apm-debug', title: 'APM 调试', icon: Operation, menuKey: 'apm-debug', hint: '启动/执行 APM 探针会话并查看链路' },
    ],
  },
  {
    key: 'change',
    label: '变更评估',
    icon: Switch,
    hint: '改动之前先评估影响：需求、合入',
    items: [
      { index: '/ram', title: '需求分析', icon: MagicStick, menuKey: 'ram-demand', hint: '需求影响分析与技术方案', match: p => p === '/ram' || ['/ram/new', '/ram/draft', '/ram/graph', '/ram/phase2'].some(s => p.startsWith(s)) },
      { index: '/merge-analysis', title: '合入分析', icon: Files, menuKey: 'merge-analysis', hint: '合入影响面分析，接入自动修复' },
    ],
  },
  {
    key: 'knowledge',
    label: '知识与技能',
    icon: Reading,
    hint: '团队共享的技能、术语与提示词',
    items: [
      { index: '/team/skills', title: '团队技能库', icon: Collection, menuKey: 'team-skills', hint: '团队共享的技能，绑定到智能体后生效' },
      { index: '/skill-market', title: '技能市场', icon: Shop, menuKey: 'skill-market', hint: '浏览与安装技能' },
      { index: '/kg-skills-kit', title: 'KG 套件', icon: Tools, menuKey: 'kg-skills-kit', hint: '知识图谱 Skills 套件（独立工具）' },
      { index: '/glossary', title: '术语库', icon: Postcard, menuKey: 'glossary', hint: '业务术语与缩写的统一维护' },
      { index: '/prompt-config', title: '提示词', icon: EditPen, menuKey: 'prompt-config', hint: '各流程使用的提示词模板' },
    ],
  },
  {
    key: 'admin',
    label: '管理后台',
    icon: Setting,
    hint: '仅管理员：成员、席位、工作区、插件、Webhook、用量、系统设置',
    adminOnly: true,
    items: [
      // 叫「成员账号」而不是「成员管理」：项目那一行也有一个「成员管理」（管的是项目成员），两个同名在引导文案里分不清
      { index: '/admin/users', title: '成员账号', icon: User, menuKey: 'settings', hint: '建账号、发邀请链接、角色与状态', adminOnly: true },
      // P8 修复（2026-12-22）：工具审批/计划审批原来是无入口的孤岛路由，管理员只能手输 URL（体验轮 P0-2）
      { index: '/admin/tool-approvals', title: '工具审批', icon: CircleCheck, menuKey: 'tool-approvals', hint: 'ask/review 门禁拦下的写与执行类工具调用，按工具+参数指纹批', adminOnly: true },
      { index: '/admin/plans', title: '计划审批', icon: DocumentChecked, menuKey: 'plans', hint: '智能体提交的可审实施方案（plan_submit 工具）', adminOnly: true },
      { index: '/team/seats', title: '席位配额', icon: Key, menuKey: 'seats', hint: '可建账号数上限与当前占用', adminOnly: true },
      { index: '/team/workspaces', title: '工作区', icon: Grid, menuKey: 'workspaces', hint: '把若干项目圈成一组，成组授权与隔离', adminOnly: true },
      { index: '/team/plugins', title: '插件', icon: Box, menuKey: 'plugins', hint: '给智能体扩展能力的插件', adminOnly: true },
      { index: '/team/webhooks', title: 'Webhook', icon: Link, menuKey: 'webhooks', hint: '接收 CodeHub 合并请求事件，联动 issue 状态', adminOnly: true },
      { index: '/team/usage', title: '用量看板', icon: PieChart, menuKey: 'usage', hint: '模型用量：按人、按项目、按模型、按天', adminOnly: true },
      { index: '/settings', title: '系统设置', icon: Setting, menuKey: 'settings', hint: '平台级系统设置', adminOnly: true },
    ],
  },
]

/** 路由 path 落在哪个导航项下（没有则 null） */
export function isItemActive(item: NavItem, path: string): boolean {
  if (item.match) return item.match(path)
  return path === item.index || path.startsWith(item.index + '/')
}

/** path 所在的分组 key（用于自动展开当前分组） */
export function groupKeyOf(path: string): string | null {
  if (isItemActive(HOME_ITEM, path)) return null
  for (const g of NAV_GROUPS) {
    if (g.items.some(i => isItemActive(i, path))) return g.key
  }
  return null
}
