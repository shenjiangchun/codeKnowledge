import { describe, expect, it } from 'vitest'
import type { IssueRelation } from '@/api/issue'
import {
  badgeText, blockConfirmCopy, blockerSummary, incomingRelations, needsBlockConfirm, openBlockers, relationBadges,
} from '../issueRelations'

function rel(over: Partial<IssueRelation>): IssueRelation {
  return {
    id: 1, fromId: '10', toId: '3', kind: 'blocked_by', toTitle: '登录改造', toStatus: 'in_progress',
    toIdentifier: 3, createdAt: 0, ...over,
  }
}

describe('openBlockers：还没完成的前置阻塞项', () => {
  it('只算「阻塞于」且目标没完成的；已完成的不算，其它关系也不算', () => {
    const list = [
      rel({}),
      rel({ id: 2, toId: '5', toTitle: '权限模型', toStatus: 'todo', toIdentifier: 5 }),
      rel({ id: 3, toId: '6', toTitle: '已做完的', toStatus: 'done', toIdentifier: 6 }),
      rel({ id: 4, kind: 'related', toStatus: 'todo' }),
      rel({ id: 5, kind: 'duplicates', toStatus: 'todo' }),
    ]
    expect(openBlockers(list).map(r => r.id)).toEqual([1, 2])
  })
})

describe('needsBlockConfirm：只有往前走才提醒', () => {
  it('进行中 / 评审中 / 已完成要确认；退回待办、待规划不用', () => {
    expect(needsBlockConfirm('in_progress')).toBe(true)
    expect(needsBlockConfirm('in_review')).toBe(true)
    expect(needsBlockConfirm('done')).toBe(true)
    expect(needsBlockConfirm('todo')).toBe(false)
    expect(needsBlockConfirm('backlog')).toBe(false)
  })
})

describe('blockConfirmCopy：确认框里写清楚还有哪几个没完成', () => {
  it('列出编号、标题和状态，状态名用中文', () => {
    const blockers = [rel({}), rel({ id: 2, toId: '5', toTitle: '权限模型', toStatus: 'todo', toIdentifier: 5 })]
    const copy = blockConfirmCopy('done', blockers)
    expect(copy.title).toBe('还有 2 个前置阻塞没完成')
    expect(copy.body).toContain('#3 登录改造（进行中）')
    expect(copy.body).toContain('#5 权限模型（待办）')
    expect(copy.body).toContain('仍要流转到「已完成」吗？')
  })

  it('超过 5 项只列前 5 项，并写明总数', () => {
    const many = Array.from({ length: 7 }, (_, i) => rel({ id: i, toId: String(i), toTitle: `任务${i}`, toStatus: 'todo', toIdentifier: i }))
    const summary = blockerSummary(many)
    expect(summary).toContain('#0 任务0')
    expect(summary).toContain('#4 任务4')
    expect(summary).not.toContain('#5 任务5')
    expect(summary).toContain('等 7 项')
  })

  it('没有编号时退回用 id；没有标题时写「（无标题）」', () => {
    expect(blockerSummary([rel({ toIdentifier: undefined as unknown as number, toTitle: '' })])).toBe('#3 （无标题）（进行中）')
  })
})

describe('incomingRelations / relationBadges / badgeText：卡片上看得出被谁阻塞、阻塞了谁', () => {
  // #10 阻塞于 #3 和 #5；#20 阻塞于 #10（#10 阻塞了 #20）；#30 和 #10 只是相关
  const byIssue = new Map<string, IssueRelation[]>([
    ['10', [rel({})]],
    ['20', [rel({ id: 2, fromId: '20', toId: '10', toTitle: '十号', toStatus: 'todo', toIdentifier: 10 })]],
    ['30', [rel({ id: 3, fromId: '30', toId: '10', kind: 'related', toStatus: 'todo' })]],
    ['40', [rel({ id: 4, fromId: '40', toId: '10', toIdentifier: 10, toStatus: 'done' })]],
  ])
  const issues: Record<string, { id: string; title: string; status: string; identifier: number }> = {
    10: { id: '10', title: '十号', status: 'todo', identifier: 10 },
    20: { id: '20', title: '二十号', status: 'in_progress', identifier: 20 },
    40: { id: '40', title: '四十号', status: 'done', identifier: 40 },
  }
  const issueOf = (id: number | string) => issues[String(id)]

  it('反向索引：toId → 指向它的依赖', () => {
    const inc = incomingRelations(byIssue)
    expect(inc.get('10')?.map(x => x.fromId)).toEqual(['20', '30', '40'])
    expect(inc.get('3')?.map(x => x.fromId)).toEqual(['10'])
    expect(inc.get('99')).toBeUndefined()
  })

  it('#10：被 #3 阻塞；阻塞了 #20（对方没完成才算）；只是「相关」的不算阻塞', () => {
    const b = relationBadges({ id: '10', parentId: '2' }, byIssue.get('10') ?? [], incomingRelations(byIssue).get('10') ?? [], issueOf)
    expect(b.blockedBy.map(r => r.toId)).toEqual(['3'])
    expect(b.blocking.map(x => x.id)).toEqual(['20'])
    expect(b.parentId).toBe('2')
    expect(badgeText(b)).toEqual({ blocked: '被 #3 阻塞', blocking: '阻塞 #20' })
  })

  it('对方已经做完的不再算「被我阻塞」；超过 3 个只列前 3 个', () => {
    const many = Array.from({ length: 4 }, (_, i) => rel({ id: i, toId: String(i), toIdentifier: i, toStatus: 'todo' }))
    const b = relationBadges({ id: '1' }, many, [], issueOf)
    expect(badgeText(b).blocked).toBe('被 #0、#1、#2 等 4 项 阻塞')
    const inc40 = incomingRelations(byIssue).get('40') ?? []
    expect(relationBadges({ id: '40' }, byIssue.get('40') ?? [], inc40, issueOf).blocking).toEqual([])
  })

  it('没有任何关系时两行都是空串', () => {
    expect(badgeText(relationBadges({ id: '99' }, [], [], issueOf))).toEqual({ blocked: '', blocking: '' })
  })
})
