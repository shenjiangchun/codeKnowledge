import { describe, expect, it } from 'vitest'
import type { PlatformCapabilities } from '@/api/team-ops'
import { agentRemovedCopy, platformCapabilityCopy, runtimeCell } from '../agentRuntime'

function cap(over: Partial<PlatformCapabilities> = {}): PlatformCapabilities {
  return {
    name: 'platform-builtin', executor: 'PiChainExecutor', canDeliverCode: false, needsProjectCodeDir: false,
    simulated: false, capability: '平台内置执行位置：只能出方案，不能改代码', ...over,
  }
}

describe('platformCapabilityCopy：执行位置留空 = 平台内置运行时，能力要写清楚', () => {
  it('不能交付代码的，绝不显示成可以交付', () => {
    const c = platformCapabilityCopy(cap({ canDeliverCode: false }))
    expect(c.deliverText).toContain('不能交付代码')
    expect(c.deliverText).not.toContain('可以交付代码')
    expect(c.tag).toBe('danger')
    expect(c.capability).toBe('平台内置执行位置：只能出方案，不能改代码')
  })

  it('能交付代码的；模拟执行要单独说明', () => {
    expect(platformCapabilityCopy(cap({ canDeliverCode: true, simulated: false })).deliverText).toContain('可以交付代码')
    const sim = platformCapabilityCopy(cap({ canDeliverCode: true, simulated: true }))
    expect(sim.deliverText).toContain('模拟执行')
    expect(sim.tag).toBe('warning')
  })

  it('需要项目代码目录而项目没登记：提示去「团队项目」登记', () => {
    const c = platformCapabilityCopy(cap({ canDeliverCode: true, needsProjectCodeDir: true }), { projectHasCodeDir: false, projectName: '交易系统' })
    expect(c.warning).toContain('「交易系统」')
    expect(c.warning).toContain('代码目录')
    expect(platformCapabilityCopy(cap({ canDeliverCode: true, needsProjectCodeDir: true }), { projectHasCodeDir: true }).warning).toBe('')
    expect(platformCapabilityCopy(cap({ needsProjectCodeDir: false }), { projectHasCodeDir: false }).warning).toBe('')
  })

  it('能力说明还没拿到 / 字段缺失：不乱说', () => {
    expect(platformCapabilityCopy(null).deliverText).toContain('正在读取')
    const c = platformCapabilityCopy(undefined)
    expect(c.warning).toBe('')
  })
})

describe('runtimeCell：列表里的执行位置', () => {
  it('留空的智能体显示「平台内置」+ 能不能交付代码', () => {
    expect(runtimeCell(null, null, cap({ canDeliverCode: true }))).toMatchObject({ text: '平台内置', note: '可交付代码' })
    expect(runtimeCell('', null, cap({ canDeliverCode: false }))).toMatchObject({ text: '平台内置', note: '不能交付代码' })
    expect(runtimeCell(null, null, cap({ canDeliverCode: true, simulated: true }))).toMatchObject({ note: '模拟执行' })
    expect(runtimeCell(null, null, undefined)).toMatchObject({ text: '平台内置', note: '' })
  })

  it('绑了成员自己的运行时：显示运行时的名字', () => {
    expect(runtimeCell('3', '张磊的笔记本', cap())).toMatchObject({ text: '张磊的笔记本', note: '' })
  })
})

describe('agentRemovedCopy：删除智能体之后的提示', () => {
  it('它名下有排队中的任务：说出取消了几条', () => {
    expect(agentRemovedCopy(3)).toBe('已删除，并取消了它名下 3 个排队中的任务')
  })

  it('没有排队中的任务（或后端没说）：只说已删除', () => {
    expect(agentRemovedCopy(0)).toBe('已删除')
    expect(agentRemovedCopy(undefined)).toBe('已删除')
    expect(agentRemovedCopy(null)).toBe('已删除')
  })
})
