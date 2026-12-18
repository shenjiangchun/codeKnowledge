import { describe, expect, it } from 'vitest'
import { analysisEmptyText, canCreateAnalysis, type AnalysisKind } from '../analysisAccess'

const kinds: AnalysisKind[] = ['ram-demand', 'ram-status', 'merge', 'log']

describe('analysisEmptyText：拍板①后成员也可发起分析，空状态不分身份', () => {
  it('成员与管理员的空状态文案一致，都指明从哪里开始', () => {
    for (const kind of kinds) {
      const memberText = analysisEmptyText(kind, false)
      const adminText = analysisEmptyText(kind, true)
      expect(memberText, kind).toBe(adminText)
      expect(memberText, kind).not.toContain('管理员')
    }
  })

  it('文案指明从哪里开始', () => {
    expect(analysisEmptyText('ram-demand', true)).toContain('创建新分析')
    expect(analysisEmptyText('merge', true)).toContain('新建分析')
    expect(analysisEmptyText('log', true)).toContain('开始分析')
    expect(analysisEmptyText('ram-status', true)).toContain('创建新分析')
  })

  it('登录成员即可新建分析（拍板①：管理员/负责人/成员）', () => {
    expect(canCreateAnalysis(true)).toBe(true)
    expect(canCreateAnalysis(false)).toBe(true)
  })
})
