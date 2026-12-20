import { describe, expect, it } from 'vitest'
import type { TeamIssue } from '@/api/issue'
import { canClaim, deniedReason, isIssueOwner, issuePermissions, withServerPermissions, type Actor } from '../issuePermissions'

function issue(over: Partial<TeamIssue> = {}): Pick<TeamIssue, 'assigneeId' | 'assigneeName' | 'reporter'> & { status?: string } {
  return {
    assigneeId: null, assigneeName: null, reporter: 'sunqi',
    ...over,
  }
}

/** 管理员，但不是这个项目的成员 */
const admin: Actor = { username: 'root', isMember: false, canManage: true, isAdmin: true }
const lead: Actor = { username: 'zhaolei', isMember: true, canManage: true, isAdmin: false }
const member: Actor = { username: 'chenchen', isMember: true, canManage: false, isAdmin: false }
const outsider: Actor = { username: 'yuyue', isMember: false, canManage: false, isAdmin: false }
const allow = { allowed: true, reason: '' }
const all: (keyof ReturnType<typeof issuePermissions>)[] = [
  'comment', 'claim', 'dispatch', 'addSubtask', 'transition', 'edit', 'relations', 'attachment', 'wakeup',
  'assign', 'priority', 'labels', 'review',
]

describe('isIssueOwner：和后端 owns() 同口径', () => {
  it('指派给我 → 我负责', () => {
    expect(isIssueOwner(issue({ assigneeId: '7', assigneeName: 'chenchen' }), 'chenchen')).toBe(true)
  })

  it('指派给别人 → 别人负责，创建人也不算', () => {
    expect(isIssueOwner(issue({ assigneeId: '7', assigneeName: 'chenchen', reporter: 'sunqi' }), 'sunqi')).toBe(false)
  })

  it('没指派时，创建人负责', () => {
    expect(isIssueOwner(issue({ reporter: 'sunqi' }), 'sunqi')).toBe(true)
    expect(isIssueOwner(issue({ reporter: 'sunqi' }), 'chenchen')).toBe(false)
  })

  it('没登录 → 谁都不算', () => {
    expect(isIssueOwner(issue({ reporter: 'sunqi' }), null)).toBe(false)
  })
})

describe('canClaim：没人负责的 Issue，项目成员可以认领', () => {
  it('成员可以认领没负责人的 Issue（哪怕创建人是别人）', () => {
    expect(canClaim(issue({ reporter: 'sunqi' }), member)).toEqual(allow)
  })

  it('已经有负责人 → 不能认领，并说明原因', () => {
    const p = canClaim(issue({ assigneeId: '9', assigneeName: 'dev' }), member)
    expect(p.allowed).toBe(false)
    expect(p.reason).toContain('已经有负责人')
  })

  it('不是项目成员 → 不能认领', () => {
    expect(canClaim(issue(), outsider).allowed).toBe(false)
  })
})

describe('issuePermissions：谁能做什么（试用 P12 / P13）', () => {
  const other = issue({ assigneeId: '9', assigneeName: 'dev', reporter: 'sunqi' })

  it('普通成员在别人负责的 Issue 下：可以评论、交给智能体、建子任务；不能流转、编辑、指派、改优先级、维护标签', () => {
    const p = issuePermissions(other, member)
    expect(p.comment).toEqual(allow)
    expect(p.dispatch).toEqual(allow)
    expect(p.addSubtask).toEqual(allow)
    expect(p.transition.allowed).toBe(false)
    expect(p.transition.reason).not.toBe('')
    expect(p.edit.allowed).toBe(false)
    expect(p.relations.allowed).toBe(false)
    expect(p.attachment.allowed).toBe(false)
    expect(p.wakeup.allowed).toBe(false)
    expect(p.assign.allowed).toBe(false)
    expect(p.assign.reason).toContain('认领')
    expect(p.priority.allowed).toBe(false)
    expect(p.labels.allowed).toBe(false)
  })

  it('自己负责的 Issue（被指派）：流转、编辑、依赖、附件、唤醒规则都可以；指派 / 优先级 / 标签仍然不行', () => {
    const mine = issue({ assigneeId: '7', assigneeName: 'chenchen', reporter: 'sunqi' })
    const p = issuePermissions(mine, member)
    expect(p.transition).toEqual(allow)
    expect(p.edit).toEqual(allow)
    expect(p.relations).toEqual(allow)
    expect(p.attachment).toEqual(allow)
    expect(p.wakeup).toEqual(allow)
    expect(p.assign.allowed).toBe(false)
    expect(p.priority.allowed).toBe(false)
    expect(p.labels.allowed).toBe(false)
  })

  it('没指派时创建人自己可以流转', () => {
    const mine = issue({ reporter: 'chenchen' })
    expect(issuePermissions(mine, member).transition).toEqual(allow)
  })

  it('项目负责人：全部可以（已经有负责人的 Issue 除外，谁都不能再认领；评审要等 Issue 到「评审中」）', () => {
    const p = issuePermissions(other, lead)
    for (const key of all) {
      if (key === 'claim') {
        expect(p.claim.allowed).toBe(false)
        continue
      }
      if (key === 'review') {
        // 不在评审中：谁都不能评
        expect(p.review.allowed).toBe(false)
        continue
      }
      expect(p[key], key).toEqual(allow)
    }
    expect(issuePermissions({ ...other, status: 'in_review' }, lead).review).toEqual(allow)
  })

  it('管理员不是项目成员时：可以管一切、可以评论、可以评审；只有建子任务和认领要求先是成员', () => {
    const p = issuePermissions(issue({ reporter: 'sunqi' }), admin)
    for (const key of all) {
      if (key === 'addSubtask' || key === 'claim') {
        expect(p[key].allowed, key).toBe(false)
        continue
      }
      if (key === 'review') {
        expect(p.review.allowed).toBe(false)
        continue
      }
      expect(p[key], key).toEqual(allow)
    }
    expect(issuePermissions(issue({ reporter: 'sunqi', status: 'in_review' }), admin).review).toEqual(allow)
  })

  it('不是项目成员、也不是负责人的（只读访客）：全部不可用，并且每项都有原因可说', () => {
    const p = issuePermissions(issue({ reporter: 'sunqi' }), outsider)
    for (const key of all) {
      expect(p[key].allowed, key).toBe(false)
      expect(p[key].reason, key).not.toBe('')
    }
  })

  it('被移出项目的人对自己原来负责的 Issue 仍可以流转、编辑（与后端 owns() 同口径）；评论、建子任务、认领不行', () => {
    // 没指派时创建人算「自己负责」：后端 changeStatus / update 只看 owns()，不要求成员身份
    const p = issuePermissions(issue({ reporter: 'yuyue' }), outsider)
    expect(p.transition).toEqual(allow)
    expect(p.edit).toEqual(allow)
    expect(p.comment.allowed).toBe(false)
    expect(p.addSubtask.allowed).toBe(false)
    expect(p.claim.allowed).toBe(false)
  })
})

describe('deniedReason：被拒时先信后端的话', () => {
  it('后端给了 message 就用它的', () => {
    expect(deniedReason('仅自己负责的 issue 可流转状态', { allowed: false, reason: '本地原因' }, '兜底')).toBe('仅自己负责的 issue 可流转状态')
  })

  it('后端没给（HTTP 层错误没有响应体）就用本地判断的原因', () => {
    expect(deniedReason(undefined, { allowed: false, reason: '本地原因' }, '兜底')).toBe('本地原因')
  })

  it('两边都没有就用兜底文字', () => {
    expect(deniedReason('  ', { allowed: true, reason: '' }, '兜底')).toBe('兜底')
  })
})

describe('review：评审通过 / 驳回（最终轮 #10）', () => {
  it('评审人 = 负责人、提单人、项目负责人；并且 Issue 要停在「评审中」', () => {
    const inReview = issue({ status: 'in_review', assigneeId: '9', assigneeName: 'chenchen' })
    expect(issuePermissions(inReview, member).review).toEqual(allow)          // 负责人
    expect(issuePermissions(inReview, { ...member, username: 'sunqi' }).review).toEqual(allow)   // 提单人
    expect(issuePermissions(inReview, lead).review).toEqual(allow)
    // 既是成员、又和这条 Issue 无关的人：不是评审人
    expect(issuePermissions(inReview, { ...member, username: 'wangwu' }).review.allowed).toBe(false)
    expect(issuePermissions(inReview, { ...member, username: 'wangwu' }).review.reason).toContain('评审人')
    expect(issuePermissions(inReview, outsider).review.allowed).toBe(false)
  })

  it('还没到评审中：评审人也不能评，原因写清楚', () => {
    const todo = issuePermissions(issue({ status: 'in_progress' }), member)
    // sunqi 是提单人；member（chenchen）不是
    expect(issuePermissions(issue({ status: 'in_progress' }), { ...member, username: 'sunqi' }).review.reason)
      .toContain('评审中')
    expect(todo.review.allowed).toBe(false)
  })
})

describe('withServerPermissions：后端 detail 给的权限优先（最终轮 #10）', () => {
  it('后端说不行的，用后端的原因把下拉置灰并说明', () => {
    const local = issuePermissions(issue(), lead)
    const merged = withServerPermissions(local, {
      status: false, priority: false, assignee: false, review: false,
      statusLockedReason: '仅自己负责的 issue 可流转状态（负责人/管理员不限）',
      priorityLockedReason: '优先级仅负责人/管理员可改',
    })
    expect(merged.transition).toEqual({ allowed: false, reason: '仅自己负责的 issue 可流转状态（负责人/管理员不限）' })
    expect(merged.priority).toEqual({ allowed: false, reason: '优先级仅负责人/管理员可改' })
    expect(merged.assign.allowed).toBe(false)
    expect(merged.review.allowed).toBe(false)
    // 没被后端覆盖的那几项原样保留
    expect(merged.comment).toEqual(local.comment)
    expect(merged.labels).toEqual(local.labels)
  })

  it('后端说行的就行，本地判断再保守也不拦；没给的字段沿用本地；后端整个没给就原样返回', () => {
    const local = issuePermissions(issue(), member)
    expect(withServerPermissions(local, { priority: true }).priority).toEqual(allow)
    expect(withServerPermissions(local, { priority: true }).transition).toEqual(local.transition)
    expect(withServerPermissions(local, { status: false }).transition.reason).toBe(local.transition.reason)
    expect(withServerPermissions(local, null)).toBe(local)
    expect(withServerPermissions(local, {})).toEqual(local)
    // 后端给了 review=true（此刻停在评审中且此人是评审人）
    expect(withServerPermissions(local, { review: true }).review).toEqual(allow)
  })
})
