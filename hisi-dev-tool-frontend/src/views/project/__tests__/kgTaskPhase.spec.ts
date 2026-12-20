import { describe, expect, it } from 'vitest'
import { kgRunningShortText, kgRunningText, kgTaskPhaseText } from '../kgTaskPhase'

describe('建图任务的阶段说法（最终轮 #17）', () => {
  it('图谱主体建完后写明在跑什么，并提醒这期间诊断不完整', () => {
    expect(kgRunningText('聚合架构现状')).toBe('图谱主体已建完，正在聚合架构现状…（这一步做完之前，诊断读到的现状还不完整）')
    expect(kgRunningText('生成语义向量')).toContain('正在生成语义向量')
    expect(kgRunningText('跨服务调用重连')).toContain('正在跨服务调用重连')
  })

  it('老后端没给阶段：还是原来的说法', () => {
    expect(kgRunningText(undefined)).toBe('正在生成知识图谱…')
    expect(kgRunningText(null)).toBe('正在生成知识图谱…')
    expect(kgRunningText('  ')).toBe('正在生成知识图谱…')
  })

  it('窄列里的短说法放得下', () => {
    expect(kgRunningShortText('聚合架构现状')).toBe('聚合中')
    expect(kgRunningShortText('生成语义向量')).toBe('向量化')
    expect(kgRunningShortText('跨服务调用重连')).toBe('收尾中')
    expect(kgRunningShortText('没见过的阶段')).toBe('生成中')
    expect(kgRunningShortText(null)).toBe('生成中')
  })

  it('只有运行中的任务带阶段文字；排队、完成、失败都不带', () => {
    expect(kgTaskPhaseText({ status: 'RUNNING', currentStep: '聚合架构现状' })).toContain('聚合架构现状')
    expect(kgTaskPhaseText({ status: 'RUNNING', currentStep: '聚合架构现状' }, true)).toBe('聚合中')
    expect(kgTaskPhaseText({ status: 'PENDING', currentStep: '聚合架构现状' })).toBe('')
    expect(kgTaskPhaseText({ status: 'COMPLETED', currentStep: '聚合架构现状' })).toBe('')
    expect(kgTaskPhaseText({ status: 'FAILED', currentStep: '聚合架构现状' })).toBe('')
  })
})
