import { describe, expect, it } from 'vitest'
import type { TeamIssue } from '@/api/issue'
import { activeTasks, countMyOpenByProject, isMyIssue, summarizeMyOpenIssues, type ProjectIssues } from '../homeSummary'

function issue(over: Partial<TeamIssue>): TeamIssue {
  return {
    id: '1', identifier: 1, projectId: 'p1', type: 'task', title: 't', description: '', status: 'todo',
    priority: 'medium', assigneeId: null, assigneeName: null, reporter: 'chenchen', parentId: null,
    revision: 1, createdAt: 1, updatedAt: 1, labels: [], ...over,
  }
}

describe('isMyIssue：比的是用户名', () => {
  it('指派给我 → 我的；指派给别人 → 创建人是我也不算；没指派时创建人算', () => {
    expect(isMyIssue(issue({ assigneeId: '7', assigneeName: 'chenchen' }), 'chenchen')).toBe(true)
    expect(isMyIssue(issue({ assigneeId: '9', assigneeName: 'sunqi', reporter: 'chenchen' }), 'chenchen')).toBe(false)
    expect(isMyIssue(issue({ reporter: 'chenchen' }), 'chenchen')).toBe(true)
    expect(isMyIssue(issue({ reporter: 'chenchen' }), null)).toBe(false)
  })
})

describe('summarizeMyOpenIssues：跨项目汇总我负责的未完成 issue', () => {
  const groups: ProjectIssues[] = [
    { projectId: 'p1', projectName: '交易', issues: [
      issue({ id: '1', title: '低优先', priority: 'low', updatedAt: 10 }),
      issue({ id: '2', title: '别人的', assigneeId: '9', assigneeName: 'sunqi' }),
      issue({ id: '3', title: '做完了', status: 'done', updatedAt: 50 }),
    ] },
    { projectId: 'p2', projectName: '网关', issues: [
      issue({ id: '4', projectId: 'p2', title: '紧急', priority: 'urgent', updatedAt: 5 }),
      issue({ id: '5', projectId: 'p2', title: '中等较新', priority: 'medium', updatedAt: 20 }),
    ] },
  ]

  it('两个项目的都算进来，带上了项目名；紧急的在前，其次新的在前', () => {
    const rows = summarizeMyOpenIssues(groups, 'chenchen')
    expect(rows.map(r => r.title)).toEqual(['紧急', '中等较新', '低优先'])
    expect(rows[0].projectName).toBe('网关')
    expect(rows[2].projectName).toBe('交易')
  })

  it('limit 截断；没登录时一条都没有', () => {
    expect(summarizeMyOpenIssues(groups, 'chenchen', 2)).toHaveLength(2)
    expect(summarizeMyOpenIssues(groups, null)).toEqual([])
  })

  it('各项目的条数只统计我负责且未完成的', () => {
    expect(countMyOpenByProject(groups, 'chenchen')).toEqual({ p1: 1, p2: 2 })
    expect(countMyOpenByProject(groups, 'nobody')).toEqual({})
  })
})

describe('activeTasks：只留排队中 / 运行中的，运行中的在前', () => {
  it('过滤和排序', () => {
    const tasks = [
      { taskId: 'a', status: 'queued', createdAt: 30 },
      { taskId: 'b', status: 'running', createdAt: 1 },
      { taskId: 'c', status: 'succeeded', createdAt: 99 },
      { taskId: 'd', status: 'queued', createdAt: 40 },
    ]
    expect(activeTasks(tasks).map(t => t.taskId)).toEqual(['b', 'd', 'a'])
    expect(activeTasks(tasks, 1)).toHaveLength(1)
  })
})
