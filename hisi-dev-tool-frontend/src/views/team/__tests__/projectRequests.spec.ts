import { describe, expect, it } from 'vitest'
import { projectRequestProblem, projectRequestStatusLabel, projectRequestTagType } from '../projectRequests'

describe('建项目申请：状态用中文', () => {
  it('三种状态的中文名和颜色；不认识的原样显示', () => {
    expect(projectRequestStatusLabel('PENDING')).toBe('待审批')
    expect(projectRequestStatusLabel('APPROVED')).toBe('已通过')
    expect(projectRequestStatusLabel('REJECTED')).toBe('未通过')
    expect(projectRequestStatusLabel('WEIRD')).toBe('WEIRD')
    expect(projectRequestStatusLabel(null)).toBe('未知')
    expect(projectRequestTagType('PENDING')).toBe('warning')
    expect(projectRequestTagType('APPROVED')).toBe('success')
    expect(projectRequestTagType('REJECTED')).toBe('info')
  })
})

describe('projectRequestProblem：提交前的检查', () => {
  it('申请：名称必填、不超过 100 个字', () => {
    expect(projectRequestProblem('create', { name: '  ', reason: '' })).toBe('请输入项目名称')
    expect(projectRequestProblem('create', { name: 'x'.repeat(101), reason: '' })).toBe('项目名称不能超过 100 个字')
    expect(projectRequestProblem('create', { name: ' 交易系统 ', reason: '' })).toBe('')
  })

  it('驳回必须写理由；通过可以不写', () => {
    expect(projectRequestProblem('reject', { name: '交易系统', reason: '  ' })).toContain('原因')
    expect(projectRequestProblem('reject', { name: '交易系统', reason: '名字不符合规范' })).toBe('')
    expect(projectRequestProblem('approve', { name: '交易系统', reason: '' })).toBe('')
  })
})
