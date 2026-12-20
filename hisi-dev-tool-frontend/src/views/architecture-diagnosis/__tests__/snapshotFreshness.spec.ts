import { describe, expect, it } from 'vitest'
import { judgeSnapshotVsCode, preferLiveReport, sameCommit, snapshotFreshnessText } from '../snapshotFreshness'

describe('架构诊断：快照和当前代码比新旧（最终轮 #13）', () => {
  it('提交一致、工作区干净：直接看快照', () => {
    const input = { snapshotCommit: '3d2cf81', headCommit: '3d2cf81f9ab', dirty: false }
    expect(judgeSnapshotVsCode(input)).toBe('current')
    expect(preferLiveReport(input)).toBe(false)
    expect(snapshotFreshnessText('current', input)).toBe('快照与代码当前提交（3d2cf81f）一致。')
    // 前后两边谁短谁长都算一致
    expect(sameCommit('3d2cf81f9ab', '3d2cf81')).toBe(true)
  })

  it('代码已经往前走了：默认给实时报告', () => {
    const input = { snapshotCommit: '3d2cf81', headCommit: 'f2666bb', dirty: false }
    expect(judgeSnapshotVsCode(input)).toBe('stale')
    expect(preferLiveReport(input)).toBe(true)
    expect(snapshotFreshnessText('stale', input)).toContain('比当前提交旧')
  })

  it('有未提交的改动：快照对应的不是现在的代码', () => {
    expect(judgeSnapshotVsCode({ snapshotCommit: 'abc1234', headCommit: 'abc1234', dirty: true })).toBe('stale')
  })

  it('旧快照没记提交：证明不了它是最新的，按旧的算', () => {
    const input = { snapshotCommit: null, headCommit: 'abc1234', dirty: false }
    expect(judgeSnapshotVsCode(input)).toBe('stale')
    expect(snapshotFreshnessText('stale', input)).toContain('没有记录对应的提交')
  })

  it('读不到当前提交（不是 git 仓库 / 接口没返回）：说不清，照旧看快照', () => {
    expect(judgeSnapshotVsCode({ snapshotCommit: 'abc', headCommit: '', dirty: false })).toBe('unknown')
    expect(judgeSnapshotVsCode({ snapshotCommit: 'abc', headCommit: null, dirty: null })).toBe('unknown')
    expect(preferLiveReport({ snapshotCommit: 'abc' })).toBe(false)
    expect(snapshotFreshnessText('unknown', { snapshotCommit: 'abc' })).toBe('')
  })

  it('提交号两边有空白的先去掉；空串不算一致', () => {
    expect(sameCommit(' abc1234 ', 'abc1234deadbeef')).toBe(true)
    expect(sameCommit('', '')).toBe(false)
    expect(sameCommit('abc', '')).toBe(false)
  })
})
