/**
 * 首页「开始使用」清单按角色给步骤（v7 试用 S4：成员的上手清单是管理员的步骤，
 * 而且平台上一有智能体就显示「配置一个智能体 已完成」）。
 *
 * 三种角色：管理员 / 项目负责人 / 普通成员。每一步的「已完成」按本人、本项目的数据判断，
 * 别人配了智能体不会让成员的这一步亮起来。纯函数，HomeView 只负责把 action 换成点击行为。
 */
export type OnboardingRole = 'admin' | 'lead' | 'member'

export interface OnboardingInput {
  isAdmin: boolean
  /** 当前团队项目的已批准负责人 */
  isLead: boolean
  /** 当前团队项目的已批准成员 */
  isMember: boolean
  /** 当前选中了团队项目 */
  hasProject: boolean
  /** 当前项目的已批准成员数 */
  approvedMemberCount: number
  /** 我配置的智能体数 */
  ownAgentCount: number
  /** 我能用的智能体数（自己的 + 项目内 / 全团队可见的） */
  usableAgentCount: number
  /** 我创建/负责的 issue 里交给过智能体的个数（第 4 步按本人操作点亮，不再看项目全局） */
  myDispatchedCount: number
  /** 成员电脑上接入的运行时数量 */
  memberRuntimeCount: number
  /** 当前项目的 Issue 总数 */
  issueCount: number
  /** 当前项目里我负责的 Issue 数 */
  myIssueCount: number
  /** 当前项目里我写的协作文档数 */
  myDocCount: number
  /** 当前项目登记了代码目录或代码仓库 */
  hasCodeLocation: boolean
}

export interface OnboardingStep {
  key: string
  title: string
  hint: string
  done: boolean
  action: string
  /** 站内跳转地址 */
  to?: string
  /** 需要页面自己处理的动作：弹出新建团队项目对话框 */
  open?: 'create-project'
}

export function onboardingRole(input: Pick<OnboardingInput, 'isAdmin' | 'isLead' | 'isMember'>): OnboardingRole {
  if (input.isAdmin) return 'admin'
  if (input.isLead) return 'lead'
  return 'member'
}

const PROJECT_DIFF =
  '它和顶栏的「分析项目」（代码仓库）是两回事：分析项目管代码图谱、架构诊断的数据范围。'

function codeStep(input: OnboardingInput): OnboardingStep {
  return {
    key: 'code',
    title: '登记代码目录和基线分支',
    hint: '在团队项目首页点「项目设置」，把服务器上的代码目录（git 仓库路径）填上。智能体读代码、写修复都靠它；不登记的话，唤醒智能体后开发阶段会失败。',
    done: input.hasProject && input.hasCodeLocation,
    action: '去登记',
    to: '/home',
  }
}

export function buildOnboardingSteps(input: OnboardingInput): OnboardingStep[] {
  if (input.isAdmin) {
    return [
      {
        key: 'project',
        title: '建一个团队项目',
        hint: `团队项目管人、Issue 和协作，成员、小队、文档都挂在它下面。${PROJECT_DIFF}`,
        done: input.hasProject,
        action: input.hasProject ? '已就绪' : '新建团队项目',
        open: input.hasProject ? undefined : 'create-project',
      },
      {
        key: 'members',
        title: '把同事加进项目',
        hint: '同事还没账号就先在「成员账号」建号，把邀请链接发给对方；再到「团队项目 → 成员管理」任命，或批准对方的加入申请。',
        done: input.approvedMemberCount >= 2,
        action: '管理项目成员',
        to: '/admin/projects',
      },
      codeStep(input),
      {
        key: 'agents',
        title: '配置一个智能体',
        hint: '智能体 = 模型 + 指令 + 技能 + 执行位置。配好之后，Issue 才能交给它去做。执行位置默认用平台内置，不用成员自己的电脑。',
        // 管理员看得到平台上全部智能体：有一个可用的就算这步就绪
        done: input.usableAgentCount > 0,
        action: '去配置',
        to: '/team/agents?new=1',
      },
      {
        key: 'runtime',
        title: '让成员的电脑接入运行时（可选）',
        hint: '想让智能体在成员自己的电脑上干活时才需要：到「运行时」按注册指引操作。只用平台内置执行的话，这一步可以不管。',
        done: input.memberRuntimeCount > 0,
        action: '查看注册指引',
        to: '/team/runtimes',
      },
      {
        key: 'issues',
        title: '发起第一个 Issue',
        hint: '在 Issues 里建单并指派给成员；存量问题可以从技术债看板一键派发成 Issue。',
        done: input.issueCount > 0,
        action: '去建单',
        to: '/team/issues?new=1',
      },
    ]
  }

  if (input.isLead) {
    return [
      {
        key: 'project',
        title: '加入一个团队项目',
        hint: `你是这个团队项目的负责人，可以任命成员、建小队、指派 Issue。${PROJECT_DIFF}`,
        done: input.isMember,
        action: '查看团队项目',
        to: '/admin/projects',
      },
      {
        key: 'members',
        title: '把同事加进项目',
        hint: '在「团队项目 → 成员管理」里任命成员，或批准同事的加入申请。同事还没账号的话，找管理员建号。',
        done: input.approvedMemberCount >= 2,
        action: '管理项目成员',
        to: '/admin/projects',
      },
      codeStep(input),
      {
        key: 'agents',
        title: '配置一个智能体',
        hint: '智能体 = 模型 + 指令 + 技能 + 执行位置。配好之后，在 Issue 里点「交给智能体」就能把活派出去。执行位置默认用平台内置。',
        done: input.ownAgentCount > 0,
        action: '去配置',
        to: '/team/agents?new=1',
      },
      {
        key: 'issues',
        title: '建单并指派给成员',
        hint: '在 Issues 里建单、拆子任务、设阻塞关系，然后指派给成员；对方会在收件箱收到通知。',
        done: input.issueCount > 0,
        action: '去建单',
        to: '/team/issues?new=1',
      },
    ]
  }

  return [
    {
      key: 'project',
      title: '加入一个团队项目',
      hint: `指派给你的 Issue、小队、文档都在团队项目里。${PROJECT_DIFF}`,
      done: input.isMember,
      action: '去申请加入',
      to: '/admin/projects',
    },
    {
      key: 'issues',
      title: '领到第一个 Issue',
      hint: '项目负责人会把 Issue 指派给你；没人负责的 Issue 也可以自己点「认领」。项目里任何成员都能在 Issue 下评论，@ 对方会进他的收件箱。',
      done: input.myIssueCount > 0,
      action: '去 Issues 看看',
      to: '/team/issues',
    },
    {
      key: 'docs',
      title: '写一篇协作文档',
      hint: '把需求、约定、检查单写成团队都看得到的文档；正文里写 @#12 可以引用第 12 号 Issue。',
      done: input.myDocCount > 0,
      action: '去写文档',
      to: '/team/docs',
    },
    {
      key: 'agent',
      title: '需要时把 Issue 交给智能体',
      hint: '项目里有可用的智能体时，在 Issue 里点「交给智能体」就能让它先做一步，进度在 Issue 里看得到。没有智能体的话请管理员或项目负责人去配置。',
      // 还没进项目不算可用：平台上的全团队智能体对「无项目的新人」照样点亮过这一步（2026-12-16 角色复测）
      done: input.isMember && input.usableAgentCount > 0,
      action: '去 Issues',
      to: '/team/issues',
    },
  ]
}
