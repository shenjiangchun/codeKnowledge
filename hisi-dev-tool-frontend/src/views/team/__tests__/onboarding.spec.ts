import { describe, expect, it } from 'vitest'
import { buildOnboardingSteps, onboardingRole, type OnboardingInput } from '../onboarding'

function input(over: Partial<OnboardingInput> = {}): OnboardingInput {
  return {
    isAdmin: false, isLead: false, isMember: false, hasProject: false,
    approvedMemberCount: 0, ownAgentCount: 0, usableAgentCount: 0, myDispatchedCount: 0, memberRuntimeCount: 0,
    issueCount: 0, myIssueCount: 0, myDocCount: 0, hasCodeLocation: false,
    ...over,
  }
}

const doneKeys = (steps: { key: string; done: boolean }[]) => steps.filter(s => s.done).map(s => s.key)

describe('onboardingRole：三种角色', () => {
  it('管理员 > 项目负责人 > 普通成员', () => {
    expect(onboardingRole(input({ isAdmin: true, isLead: true }))).toBe('admin')
    expect(onboardingRole(input({ isLead: true }))).toBe('lead')
    expect(onboardingRole(input())).toBe('member')
  })
})

describe('buildOnboardingSteps：按角色给步骤', () => {
  it('三种角色拿到的不是同一份清单', () => {
    const admin = buildOnboardingSteps(input({ isAdmin: true })).map(s => s.key)
    const lead = buildOnboardingSteps(input({ isLead: true, isMember: true })).map(s => s.key)
    const member = buildOnboardingSteps(input()).map(s => s.key)
    expect(admin).not.toEqual(lead)
    expect(lead).not.toEqual(member)
    expect(admin).not.toEqual(member)
  })

  it('普通成员的清单里没有「配置智能体」「接入运行时」这类管理员步骤', () => {
    const steps = buildOnboardingSteps(input())
    const text = steps.map(s => `${s.title}${s.hint}`).join()
    expect(text).not.toContain('注册指引')
    expect(steps.some(s => s.title === '配置一个智能体')).toBe(false)
    expect(steps[0].key).toBe('project')
    expect(steps[0].action).toBe('去申请加入')
  })

  it('别人配了智能体，不会让成员的清单凭空多出已完成项', () => {
    // 平台上已有智能体，但成员还没进任何项目：这一步不算完成（2026-12-16 角色复测）
    const steps = buildOnboardingSteps(input({ usableAgentCount: 3 }))
    expect(doneKeys(steps)).toEqual([])
    // 进了项目、项目里有可用智能体，才算「可以交给智能体」
    const joined = buildOnboardingSteps(input({ isMember: true, hasProject: true, usableAgentCount: 3 }))
    expect(doneKeys(joined)).toEqual(['project', 'agent'])
    // 换成负责人的清单：「配置一个智能体」看的是自己配了几个，别人配的不算
    const lead = buildOnboardingSteps(input({ isLead: true, isMember: true, hasProject: true, usableAgentCount: 3 }))
    expect(lead.find(s => s.key === 'agents')?.done).toBe(false)
    expect(doneKeys(lead)).toEqual(['project'])
  })

  it('管理员：第一步是建项目，没项目时点击要弹出新建对话框', () => {
    const steps = buildOnboardingSteps(input({ isAdmin: true }))
    expect(steps[0]).toMatchObject({ key: 'project', done: false, open: 'create-project' })
    const ready = buildOnboardingSteps(input({ isAdmin: true, hasProject: true }))
    expect(ready[0].done).toBe(true)
    expect(ready[0].open).toBeUndefined()
  })

  it('管理员和项目负责人都有「登记代码仓库和代码目录」这一步，登记过才算完成', () => {
    for (const over of [{ isAdmin: true }, { isLead: true, isMember: true }]) {
      const steps = buildOnboardingSteps(input({ ...over, hasProject: true }))
      expect(steps.some(s => s.key === 'code')).toBe(true)
      expect(steps.find(s => s.key === 'code')?.done).toBe(false)
      expect(buildOnboardingSteps(input({ ...over, hasProject: true, hasCodeLocation: true })).find(s => s.key === 'code')?.done).toBe(true)
    }
  })

  it('没完成的步骤要么能跳转、要么有页面动作，不会出现点了没反应的按钮', () => {
    for (const over of [{ isAdmin: true }, { isLead: true, isMember: true }, {}]) {
      for (const s of buildOnboardingSteps(input(over))) {
        if (s.done) continue // 已完成的步骤显示「已完成」，不出按钮
        expect(Boolean(s.to) || Boolean(s.open), s.key).toBe(true)
      }
    }
  })
})
