import { describe, expect, it } from 'vitest'

import { formatEpoch } from './formatEpoch'

describe('formatEpoch', () => {
  it('数字与数字字符串的毫秒时间戳格式化成同一个时间', () => {
    const ms = 1796742843000
    expect(formatEpoch(String(ms))).toBe(formatEpoch(ms))
    expect(formatEpoch(String(ms))).toMatch(/2026/)
  })

  it('数字字符串不能直接 new Date（回归：会话列表页的 Invalid Date）', () => {
    expect(new Date('1796742843000').getTime()).toBeNaN()
    expect(formatEpoch('1796742843000')).not.toMatch(/Invalid Date/)
  })

  it('空值与非法值显示占位符，不抛异常', () => {
    for (const v of [null, undefined, '', 0, 'abc', ' ', NaN]) {
      expect(formatEpoch(v), String(v)).toBe('—')
    }
    expect(formatEpoch(null, { fallback: '-' })).toBe('-')
  })

  it('seconds：后端存秒的时间戳先乘 1000', () => {
    const s = 1796742843
    expect(formatEpoch(String(s), { seconds: true })).toBe(formatEpoch(s * 1000))
  })

  it('可指定 locale 与格式选项', () => {
    const ms = Date.UTC(2026, 0, 2, 3, 4, 5)
    const text = formatEpoch(String(ms), { locale: 'en-US', localeOptions: { timeZone: 'UTC', hour: '2-digit', minute: '2-digit', hour12: false } })
    expect(text).toBe('03:04')
  })
})
