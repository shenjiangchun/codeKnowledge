import { describe, expect, it } from 'vitest'
import { RAM_NODE_LABELS, parseHitlGate, ramNodeLabel } from '../ram'

describe('ramNodeLabel：节点名一律显示中文', () => {
  it('五个节点都有中文名；不认识的和空的兜底', () => {
    expect(RAM_NODE_LABELS).toEqual({ clarify: '澄清', impact: '影响分析', implement: '实现方案', verify: '校验', tech_plan: '技术方案' })
    expect(ramNodeLabel('verify')).toBe('校验')
    expect(ramNodeLabel('tech_plan')).toBe('技术方案')
    expect(ramNodeLabel('whatever')).toBe('whatever')
    expect(ramNodeLabel(null)).toBe('—')
    expect(ramNodeLabel('')).toBe('—')
  })
})

describe('parseHitlGate：人工门摘要', () => {
  it('校验门：带 kind / title / blockers / attempt / autoReworkDone', () => {
    expect(parseHitlGate({
      nodeName: 'verify', output: { pass: false }, kind: 'verify_rework', title: '校验未通过，需要返工',
      blockers: ['验收标准 2 没有对应步骤'], attempt: 2, autoReworkDone: true,
    })).toEqual({
      nodeName: 'verify', kind: 'verify_rework', title: '校验未通过，需要返工',
      blockers: ['验收标准 2 没有对应步骤'], attempt: 2, autoReworkDone: true,
    })
  })

  it('普通节点确认：没有的补成空值', () => {
    expect(parseHitlGate({ nodeName: 'impact', output: {} }))
      .toEqual({ nodeName: 'impact', kind: null, title: null, blockers: [], attempt: null, autoReworkDone: false })
  })

  it('没有 nodeName、或者根本不是对象，都当成没有人工门', () => {
    expect(parseHitlGate({ kind: 'verify_rework' })).toBeNull()
    expect(parseHitlGate(null)).toBeNull()
    expect(parseHitlGate(undefined)).toBeNull()
  })

  it('blockers 里混进对象时转成文字，不丢项', () => {
    expect(parseHitlGate({ nodeName: 'verify', blockers: ['a', { rule: 'b' }, ''] })?.blockers).toEqual(['a', '{"rule":"b"}'])
  })
})
