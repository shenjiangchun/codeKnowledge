import { describe, expect, it } from 'vitest'
import {
  agoText, canCancelTask, canRetryTask, gateBadge, isTaskActive, isWaitingDecision, queuedTaskHint, reachedGate,
  taskActivity, taskProgress, taskStatusLabel, taskStatusTagType,
} from '../taskStatus'

describe('taskStatus：智能体任务的状态口径', () => {
  it('状态名统一叫法，不留英文', () => {
    expect(taskStatusLabel('queued')).toBe('排队中')
    expect(taskStatusLabel('dispatched')).toBe('排队中')
    expect(taskStatusLabel('running')).toBe('运行中')
    expect(taskStatusLabel('succeeded')).toBe('成功')
    expect(taskStatusLabel('done')).toBe('成功')
    expect(taskStatusLabel('failed')).toBe('失败')
    expect(taskStatusLabel('cancelled')).toBe('已取消')
    expect(taskStatusLabel('RUNNING')).toBe('运行中')
    expect(taskStatusLabel('something-new')).toBe('something-new')
    expect(taskStatusLabel(null)).toBe('未知')
  })

  it('标签颜色', () => {
    expect(taskStatusTagType('running')).toBe('primary')
    expect(taskStatusTagType('succeeded')).toBe('success')
    expect(taskStatusTagType('failed')).toBe('danger')
    expect(taskStatusTagType('queued')).toBe('info')
    expect(taskStatusTagType('whatever')).toBe('info')
  })

  it('排队中和运行中算「进行中」；成功、失败、已取消不算', () => {
    expect(isTaskActive('queued')).toBe(true)
    expect(isTaskActive('dispatched')).toBe(true)
    expect(isTaskActive('running')).toBe(true)
    expect(isTaskActive('succeeded')).toBe(false)
    expect(isTaskActive('failed')).toBe(false)
    expect(isTaskActive('cancelled')).toBe(false)
    expect(isTaskActive(undefined)).toBe(false)
  })

  it('排队中和运行中的任务可以取消；已请求取消的不再给按钮；结束的不能取消', () => {
    expect(canCancelTask({ status: 'queued' })).toBe(true)
    expect(canCancelTask({ status: 'running' })).toBe(true)
    expect(canCancelTask({ status: 'running', cancelRequested: true })).toBe(false)
    expect(canCancelTask({ status: 'failed' })).toBe(false)
    expect(canCancelTask({ status: 'succeeded' })).toBe(false)
  })

  it('失败和已取消的任务可以重试', () => {
    expect(canRetryTask({ status: 'failed', failureReason: 'x' })).toBe(true)
    expect(canRetryTask({ status: 'cancelled' })).toBe(true)
    expect(canRetryTask({ status: 'canceled' })).toBe(true)
    expect(canRetryTask({ status: 'succeeded' })).toBe(false)
    expect(canRetryTask({ status: 'running' })).toBe(false)
  })

  it('进度：数字、数字字符串都能读；越界夹到 0–100；空的和非法的返回 null', () => {
    expect(taskProgress({ progress: 42 })).toBe(42)
    expect(taskProgress({ progress: '66.4' })).toBe(66)
    expect(taskProgress({ progress: 180 })).toBe(100)
    expect(taskProgress({ progress: -3 })).toBe(0)
    expect(taskProgress({ progress: null })).toBeNull()
    expect(taskProgress({ progress: '' })).toBeNull()
    expect(taskProgress({ progress: 'abc' })).toBeNull()
    expect(taskProgress({})).toBeNull()
  })

  it('排队中的任务说清楚为什么还没开始；已请求取消、已接单、不是排队态各有说法', () => {
    expect(queuedTaskHint({ status: 'queued' }, '张磊的笔记本')).toContain('「张磊的笔记本」接单')
    expect(queuedTaskHint({ status: 'queued' }, null)).toContain('平台内置运行时')
    expect(queuedTaskHint({ status: 'queued', cancelRequested: true }, null)).toBe('已请求取消，等执行位置停下')
    expect(queuedTaskHint({ status: 'dispatched' }, null)).toContain('已接单')
    expect(queuedTaskHint({ status: 'running' }, null)).toBe('')
    expect(queuedTaskHint({ status: 'failed' }, null)).toBe('')
  })

  it('后端在任务行上给了排队原因就直接用（并发已满 / 执行位置离线 / 平台满了），不再靠执行位置推断；空串、空白仍走推断', () => {
    expect(queuedTaskHint({ status: 'queued', queueReason: '执行位置「赵雷的笔记本」离线，它上线后才会开始' }, null))
      .toBe('执行位置「赵雷的笔记本」离线，它上线后才会开始')
    expect(queuedTaskHint({ status: 'queued', queueReason: '「周报助手开发智能体」同时最多跑 1 个任务，现在都忙着；前面的做完就开始' }, '张磊的笔记本'))
      .toContain('同时最多跑 1 个任务')
    expect(queuedTaskHint({ status: 'queued', queueReason: '' }, '张磊的笔记本')).toContain('「张磊的笔记本」接单')
    expect(queuedTaskHint({ status: 'queued', queueReason: '   ' }, null)).toContain('平台内置运行时')
    expect(queuedTaskHint({ status: 'queued', queueReason: '排队中，马上开始', cancelRequested: true }, null))
      .toBe('已请求取消，等执行位置停下')
  })

  it('最终轮 #9：停在人工门上的任务是「等待决策」，算没结束（页面接着轮询）、可以取消', () => {
    expect(taskStatusLabel('waiting_decision')).toBe('等待决策')
    expect(taskStatusTagType('waiting_decision')).toBe('warning')
    expect(isWaitingDecision('waiting_decision')).toBe(true)
    expect(isWaitingDecision('running')).toBe(false)
    expect(isTaskActive('waiting_decision')).toBe(true)
    expect(canCancelTask({ status: 'waiting_decision' })).toBe(true)
    expect(canCancelTask({ status: 'waiting_decision', cancelRequested: true })).toBe(false)
  })

  it('最终轮 #9：人工门上的卡片——等人的写「等你决策」，拍过板的写结论，被 newer 方案取代的如实标', () => {
    expect(gateBadge({ status: 'waiting_decision' }, false)).toBe('等你决策 · 回复「确认」对它生效')
    expect(gateBadge({ status: 'waiting_decision', cancelRequested: true }, false)).toBe('等待决策 · 已请求取消')
    expect(gateBadge({ status: 'waiting_decision' }, true)).toBe('已被新方案取代')
    expect(gateBadge({ status: 'succeeded', decision: true, stageLabel: '方案已确认 · 后续见任务 #71' }, false))
      .toBe('方案已确认')
    expect(gateBadge({ status: 'succeeded', decision: true, stageLabel: '方案已驳回 · 没有后续任务' }, false))
      .toBe('方案已驳回')
    expect(gateBadge({ status: 'succeeded', decision: true, stageLabel: '决策人追问，待答复 · 后续见任务 #72' }, false))
      .toBe('决策人追问，待答复')
    expect(gateBadge({ status: 'succeeded', decision: true, stageLabel: '方案已确认 · 后续见任务 #71' }, true))
      .toBe('已被新方案取代')
    // 没到过人工门的任务（取证就失败、正常写规格）不挂这个标签
    expect(gateBadge({ status: 'succeeded' }, false)).toBe('')
    expect(gateBadge({ status: 'failed' }, false)).toBe('')
    expect(gateBadge({ status: 'running' }, false)).toBe('')
  })

  it('最终轮 #9：到过人工门的任务 = 还在等的 + 拍过板的', () => {
    expect(reachedGate({ status: 'waiting_decision' })).toBe(true)
    expect(reachedGate({ status: 'succeeded', decision: true })).toBe(true)
    expect(reachedGate({ status: 'succeeded' })).toBe(false)
    expect(reachedGate({ status: 'running' })).toBe(false)
  })

  it('最终轮 #12：卡片上的「最近活动」——后端给了时间、步数、最近一条说明', () => {
    expect(agoText(12)).toBe('刚刚')
    expect(agoText(5 * 60)).toBe('5 分钟前')
    expect(agoText(3 * 3600 + 59 * 60)).toBe('3 小时前')

    const running = taskActivity({
      status: 'running', idleSeconds: 95, stepsInStage: 6, lastMessage: 'Running tests: 42 passed',
    })
    expect(running.level).toBe('ok')
    expect(running.text).toBe('最近活动：1 分钟前 · 本阶段 6 步｜Running tests: 42 passed')

    // 没有过程说明时只有时间和步数；步数是 0 就不写
    expect(taskActivity({ status: 'running', idleSeconds: 30, stepsInStage: 0 }).text).toBe('最近活动：刚刚')
    // 后端没给活动信息：不出这一行，而不是写「刚刚」糊弄
    expect(taskActivity({ status: 'running' })).toEqual({ level: 'quiet', text: '' })
    // 数字字符串也能读
    expect(taskActivity({ status: 'running', idleSeconds: '125', stepsInStage: '3' }).text).toBe('最近活动：2 分钟前 · 本阶段 3 步')
    // 结束的任务不写步数
    expect(taskActivity({ status: 'failed', idleSeconds: 600, stepsInStage: 4, lastMessage: '编译失败' }).text)
      .toBe('最近活动：10 分钟前｜编译失败')
  })

  it('最终轮 #12：运行中且后端判了卡住，明确说「可能卡住」并带上最近一条说明', () => {
    const stuck = taskActivity({
      status: 'running', idleSeconds: 26 * 60, stepsInStage: 2, lastMessage: 'mvn test 启动中', stuck: true,
    })
    expect(stuck.level).toBe('stuck')
    expect(stuck.text).toBe('可能卡住：已经 26 分钟没有新进展（最近一条：mvn test 启动中）。可以再等一会，或在「会话」页看它停在哪一步。')
    // 没有最近一条时括号不出现
    expect(taskActivity({ status: 'running', idleSeconds: 26 * 60, stuck: true }).text)
      .toBe('可能卡住：已经 26 分钟没有新进展。可以再等一会，或在「会话」页看它停在哪一步。')
    // 不在运行中的任务即使带了 stuck 也不说卡住
    expect(taskActivity({ status: 'succeeded', idleSeconds: 9000, stuck: true }).level).toBe('ok')
  })

  it('最终轮 #9：等待决策的任务，活动那一行说的是等人拍板', () => {
    expect(taskActivity({ status: 'waiting_decision', idleSeconds: 3600, stuck: true })).toEqual({
      level: 'ok',
      text: '等你拍板：在评论里回复「确认 A」继续；「驳回：原因」重出方案；「追问：问题」补充说明',
    })
  })
})
