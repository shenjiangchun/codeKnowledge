import { describe, expect, it } from 'vitest'
import type { TeamIssue } from '@/api/issue'
import {
  emptyFilters, filtersFromQuery, filtersToQuery, hasAnyFilter, matchesClientFilters, parseFilters,
  serializeFilters, stripFilterQuery, toServerParams, type IssueFilterState,
} from '../issueFilters'

function state(over: Partial<IssueFilterState> = {}): IssueFilterState {
  return { ...emptyFilters(), ...over }
}

function issue(over: Partial<TeamIssue> = {}): Pick<TeamIssue, 'status' | 'assigneeId' | 'labels'> {
  return { status: 'todo', assigneeId: '7', labels: ['前端'], ...over }
}

describe('toServerParams：单值交给服务端，多值留给客户端', () => {
  it('什么都没选：不带任何筛选参数', () => {
    expect(toServerParams(state())).toEqual({ status: undefined, priority: undefined, assigneeId: undefined, labelId: undefined, source: undefined, q: undefined })
  })

  it('每个维度只选一个值：照旧下发给服务端（含「未指派」assigneeId=0）', () => {
    const f = state({ status: ['todo'], assigneeId: ['0'], labelId: ['3'], priority: 'high', source: 'log', q: ' 登录 ' })
    expect(toServerParams(f)).toEqual({ status: 'todo', priority: 'high', assigneeId: '0', labelId: '3', source: 'log', q: '登录' })
  })

  it('选了多个值：这个维度不下发，由客户端过滤', () => {
    const f = state({ status: ['todo', 'in_progress'], assigneeId: ['7', '8'], labelId: ['1', '2'] })
    const p = toServerParams(f)
    expect(p.status).toBeUndefined()
    expect(p.assigneeId).toBeUndefined()
    expect(p.labelId).toBeUndefined()
  })
})

describe('matchesClientFilters：多值维度在列表上过滤', () => {
  const labels = { '1': '前端', '2': '后端' }

  it('状态多选 = 命中任意一个', () => {
    const f = state({ status: ['todo', 'in_progress'] })
    expect(matchesClientFilters(issue({ status: 'todo' }), f)).toBe(true)
    expect(matchesClientFilters(issue({ status: 'in_progress' }), f)).toBe(true)
    expect(matchesClientFilters(issue({ status: 'done' }), f)).toBe(false)
  })

  it('负责人多选可以带上「未指派」（0）', () => {
    const f = state({ assigneeId: ['0', '8'] })
    expect(matchesClientFilters(issue({ assigneeId: null }), f)).toBe(true)
    expect(matchesClientFilters(issue({ assigneeId: '8' }), f)).toBe(true)
    expect(matchesClientFilters(issue({ assigneeId: '7' }), f)).toBe(false)
  })

  it('标签多选是「或」：带其中任意一个标签就算', () => {
    const f = state({ labelId: ['1', '2'] }, )
    expect(matchesClientFilters(issue({ labels: ['后端', '性能'] }), f, labels)).toBe(true)
    expect(matchesClientFilters(issue({ labels: ['性能'] }), f, labels)).toBe(false)
    expect(matchesClientFilters(issue({ labels: [] }), f, labels)).toBe(false)
  })

  it('单值维度不在客户端重复过滤（服务端已经过滤过）', () => {
    const f = state({ status: ['done'], assigneeId: ['0'], labelId: ['1'] })
    expect(matchesClientFilters(issue({ status: 'todo', assigneeId: '7', labels: [] }), f, labels)).toBe(true)
  })

  it('三个维度同时多选：都要满足', () => {
    const f = state({ status: ['todo', 'done'], assigneeId: ['7', '9'], labelId: ['1'] })
    expect(matchesClientFilters(issue({ status: 'done', assigneeId: '9', labels: ['前端'] }), f, labels)).toBe(true)
    expect(matchesClientFilters(issue({ status: 'done', assigneeId: '8', labels: ['前端'] }), f, labels)).toBe(false)
  })
})

describe('hasAnyFilter', () => {
  it('任意一个维度有值就算', () => {
    expect(hasAnyFilter(state())).toBe(false)
    expect(hasAnyFilter(state({ q: '  ' }))).toBe(false)
    expect(hasAnyFilter(state({ status: ['todo'] }))).toBe(true)
    expect(hasAnyFilter(state({ priority: 'high' }))).toBe(true)
    expect(hasAnyFilter(state({ q: 'x' }))).toBe(true)
  })
})

describe('保存视图：多选能存能读，旧的单值视图照样能用', () => {
  it('多选存成数组，同时保留单值字段（只有正好选一个值时）', () => {
    const saved = serializeFilters(state({ status: ['todo', 'done'], assigneeId: ['7'], q: '登录' }), 'p1')
    expect(saved).toMatchObject({
      projectId: 'p1', status: null, statuses: ['todo', 'done'], assigneeId: '7', assigneeIds: ['7'], q: '登录',
    })
  })

  it('读回来和存进去的一致', () => {
    const f = state({ status: ['todo', 'in_progress'], assigneeId: ['0', '7'], labelId: ['1', '2'], priority: 'high', source: 'log', q: '登录' })
    expect(parseFilters(JSON.stringify(serializeFilters(f, 'p1')))).toEqual(f)
  })

  it('旧格式（只有单值字段）读成单元素数组', () => {
    expect(parseFilters({ status: 'todo', assigneeId: '0', labelId: '3', priority: 'high', source: null, q: null }))
      .toEqual(state({ status: ['todo'], assigneeId: ['0'], labelId: ['3'], priority: 'high' }))
  })

  it('数据非法返回 null，由界面提示', () => {
    expect(parseFilters('{not json')).toBeNull()
    expect(parseFilters(null)).toBeNull()
    expect(parseFilters('[]')).toBeNull()
  })
})

describe('URL query：刷新后筛选保持', () => {
  it('只带有值的维度；多值用逗号连接', () => {
    expect(filtersToQuery(state({ status: ['todo', 'done'], assigneeId: ['0', '7'], q: ' 登录 ' })))
      .toEqual({ status: 'todo,done', assignee: '0,7', q: '登录' })
    expect(filtersToQuery(state())).toEqual({})
  })

  it('写进去再读回来和原来的一致', () => {
    const f = state({ status: ['todo', 'in_progress'], assigneeId: ['7'], labelId: ['1', '2'], priority: 'high', source: 'log', q: '登录' })
    expect(filtersFromQuery(filtersToQuery(f))).toEqual(f)
  })

  it('空串、数组形式的非法值都当成没选', () => {
    expect(filtersFromQuery({ status: '', assignee: ['a', 'b'], priority: ['x'], q: ' ', label: ' , 3 ,' }))
      .toEqual(state({ labelId: ['3'] }))
  })

  it('清掉筛选键时保留别的 query 参数', () => {
    expect(stripFilterQuery({ status: 'todo', project: 'p1', scope: 'all', q: 'x' })).toEqual({ project: 'p1', scope: 'all' })
  })
})
