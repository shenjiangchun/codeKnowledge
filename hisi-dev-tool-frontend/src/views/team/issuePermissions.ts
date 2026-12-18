import type { TeamIssue } from '@/api/issue'

/**
 * Issue 抽屉里的权限口径（v7 试用 P12 / P13）。
 *
 * 和后端 IssueController 保持同一套判断：
 * - 评论、交给智能体：项目内任何（已批准的）成员都可以，管理员不限；
 * - 认领：项目成员 + 这条 Issue 还没有负责人；
 * - 建子任务：项目成员（管理员也要求先是项目成员——建单接口就是这么判的）；
 * - 流转状态、编辑内容、维护依赖、传附件、加唤醒规则：「自己负责」的 Issue，或项目负责人 / 管理员；
 * - 指派、改优先级、维护标签：只有项目负责人 / 管理员。
 * 「自己负责」= 指派给我，或者还没指派时我是创建人。
 *
 * 这里的函数是纯函数：界面用它决定按钮是显示、置灰还是给一句原因，
 * 不再出现「控件是亮的、点了才被拒」。
 */
export interface Permission {
  allowed: boolean
  /** 不允许时的原因（给用户看的一句话）；允许时为空串 */
  reason: string
}

export interface Actor {
  username: string | null
  /** 已批准的项目成员 */
  isMember: boolean
  /** 管理员或项目负责人 */
  canManage: boolean
  isAdmin: boolean
}

export type IssueOwnerFields = Pick<TeamIssue, 'assigneeId' | 'assigneeName' | 'reporter'>

const OK: Permission = { allowed: true, reason: '' }
const deny = (reason: string): Permission => ({ allowed: false, reason })

const NOT_MEMBER = '加入团队项目后才能做这一步'
const NOT_OWNER = '只有这条 Issue 的负责人（没人负责时是创建人）、项目负责人和管理员可以这么做'

function hasAssignee(issue: IssueOwnerFields): boolean {
  return issue.assigneeId !== null && issue.assigneeId !== undefined
}

/** 「自己负责」：与后端 IssueController.owns() 同口径。 */
export function isIssueOwner(issue: IssueOwnerFields, username: string | null): boolean {
  if (!username) return false
  if (hasAssignee(issue)) return issue.assigneeName === username
  return issue.reporter === username
}

/** 没有负责人时，项目成员可以把自己设为负责人（认领）。 */
export function canClaim(issue: IssueOwnerFields, actor: Actor): Permission {
  if (!actor.isMember) return deny(NOT_MEMBER)
  if (hasAssignee(issue)) return deny('这条 Issue 已经有负责人了')
  return OK
}

export interface IssuePermissions {
  comment: Permission
  claim: Permission
  dispatch: Permission
  addSubtask: Permission
  transition: Permission
  edit: Permission
  relations: Permission
  attachment: Permission
  wakeup: Permission
  assign: Permission
  priority: Permission
  labels: Permission
}

export function issuePermissions(issue: IssueOwnerFields, actor: Actor): IssuePermissions {
  const member: Permission = actor.isMember ? OK : deny(NOT_MEMBER)
  const memberOrAdmin: Permission = actor.isMember || actor.isAdmin ? OK : deny(NOT_MEMBER)
  const owner = isIssueOwner(issue, actor.username)
  const ownerOrManage: Permission = owner || actor.canManage
    ? OK
    : deny(actor.isMember || actor.isAdmin ? NOT_OWNER : NOT_MEMBER)
  return {
    comment: memberOrAdmin,
    claim: canClaim(issue, actor),
    dispatch: memberOrAdmin,
    addSubtask: member,
    transition: ownerOrManage,
    edit: ownerOrManage,
    relations: ownerOrManage,
    attachment: ownerOrManage,
    wakeup: ownerOrManage,
    assign: actor.canManage ? OK : deny('指派由项目负责人或管理员操作；没人负责的 Issue 可以自己点「认领」'),
    priority: actor.canManage ? OK : deny('优先级由项目负责人或管理员修改'),
    labels: actor.canManage ? OK : deny('标签由项目负责人或管理员维护'),
  }
}

/**
 * 操作被拒时给用户看的原因：优先用后端返回的 message（它最准），没有再用本地的判断结果。
 * 纯函数版本不弹提示，界面层拿到文字后自己决定怎么展示。
 */
export function deniedReason(backendMessage: string | undefined, local: Permission, fallback: string): string {
  if (backendMessage && backendMessage.trim()) return backendMessage
  if (!local.allowed && local.reason) return local.reason
  return fallback
}
