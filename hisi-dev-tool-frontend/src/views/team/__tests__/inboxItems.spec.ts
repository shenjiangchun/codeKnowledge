import { describe, expect, it } from 'vitest'
import { INBOX_TYPES, dedupeInboxItems, inboxBodyLead, inboxBodyWithName, inboxTarget } from '../inboxItems'

function item(id: number, type: string, body: string, over: Record<string, unknown> = {}) {
  return { id, userId: 1, type, issueId: null, taskId: null, body, readAt: null, createdAt: id, ...over }
}

describe('dedupeInboxItems：同一条评论不显示成两行', () => {
  it('类型、对象、正文都一样的只留最新的那条，顺序不变', () => {
    const rows = [
      item(5, 'MENTION', '陈晨 在评论中 @了你：看一下', { issueId: 12 }),
      item(4, 'MENTION', '陈晨 在评论中 @了你：看一下', { issueId: 12 }),
      item(3, 'ASSIGNED', 'issue #12「登录」已指派给你', { issueId: 12 }),
      item(2, 'MENTION', '陈晨 在评论中 @了你：看一下', { issueId: 13 }),
    ]
    expect(dedupeInboxItems(rows).map(r => r.id)).toEqual([5, 3, 2])
  })

  it('正文相同但对象不同、或者已读状态不同的，各自保留', () => {
    const rows = [
      item(9, 'RUN_FAILED', '任务失败', { taskId: 1 }),
      item(8, 'RUN_FAILED', '任务失败', { taskId: 2 }),
      item(7, 'MENTION', '同样的话', { issueId: 1 }),
      item(6, 'MENTION', '同样的话 ', { issueId: 1, readAt: 100 }),
    ]
    expect(dedupeInboxItems(rows).map(r => r.id)).toEqual([9, 8, 7])
  })

  it('没有重复时原样返回', () => {
    const rows = [item(2, 'ASSIGNED', 'a'), item(1, 'MENTION', 'b')]
    expect(dedupeInboxItems(rows)).toEqual(rows)
  })
})

describe('inboxTarget：点一条通知去哪里', () => {
  it('有 issue 的去 Issues，有任务的去会话页；建项目的申请去团队项目页的申请页签', () => {
    expect(inboxTarget({ type: 'ASSIGNED', issueId: 3, taskId: null })).toBe('/team/issues')
    expect(inboxTarget({ type: 'RUN_FAILED', issueId: null, taskId: 8 })).toBe('/team/sessions')
    expect(inboxTarget({ type: 'PROJECT_REQUEST', issueId: null, taskId: null })).toBe('/admin/projects?tab=requests')
    expect(inboxTarget({ type: 'SEAT_WARNING', issueId: null, taskId: null })).toBe('/team/seats')
    expect(inboxTarget({ type: 'WHATEVER', issueId: null, taskId: null })).toBeNull()
  })

  it('新类型有中文名和颜色', () => {
    // PROJECT_REQUEST = 加入项目申请（apply 触发的审批通知），不是「建项目申请」（后者走团队项目页的申请页签）
    expect(INBOX_TYPES.PROJECT_REQUEST.label).toBe('项目申请')
  })
})

describe('通知正文开头的用户名换成姓名', () => {
  const nameOf = (u: string) => ({ zhaolei: '赵雷', sunqi: '孙琦' } as Record<string, string>)[u] ?? u

  it('开头是用户名就换成姓名，其余正文原样保留', () => {
    expect(inboxBodyLead('zhaolei 在评论中 @了你：看一下 #12')).toBe('zhaolei')
    expect(inboxBodyWithName('zhaolei 在评论中 @了你：看一下 #12', nameOf)).toBe('赵雷 在评论中 @了你：看一下 #12')
    expect(inboxBodyWithName('sunqi 申请建团队项目「交易系统」：给网关小组用', nameOf)).toBe('孙琦 申请建团队项目「交易系统」：给网关小组用')
  })

  it('开头不是用户名（issue #12「…」已指派给你）或者本人没填姓名：正文不变', () => {
    expect(inboxBodyWithName('issue #12「登录」已指派给你', nameOf)).toBe('issue #12「登录」已指派给你')
    expect(inboxBodyWithName('chenchen 在评论中 @了你：好', nameOf)).toBe('chenchen 在评论中 @了你：好')
    expect(inboxBodyLead('')).toBe('')
    expect(inboxBodyWithName('', nameOf)).toBe('')
  })
})
