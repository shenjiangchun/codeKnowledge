import { describe, expect, it } from 'vitest'
import {
  canCancelTask, canRetryTask, isTaskActive, queuedTaskHint, taskProgress, taskStatusLabel, taskStatusTagType,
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
})
