/**
 * 把后端给的时间戳格式化成本地时间串。
 *
 * 全局 JacksonConfig 把 Long 一律序列化成字符串，所以「数字时间戳」到了前端既可能是 number 也可能是数字字符串；
 * 直接 new Date('1796742843000') 得到 Invalid Date（v6.0 三个会话列表页实测）。这里统一先 Number() 再构造。
 */
export interface FormatEpochOptions {
  /** 后端存的是秒（如 remote_project.last_sync_at）时传 true */
  seconds?: boolean
  /** 空值 / 非法值时显示的占位 */
  fallback?: string
  locale?: string | string[]
  localeOptions?: Intl.DateTimeFormatOptions
}

export function formatEpoch(
  value: number | string | null | undefined,
  options: FormatEpochOptions = {},
): string {
  const { seconds = false, fallback = '—', locale, localeOptions } = options
  if (value === null || value === undefined || value === '') return fallback
  const n = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(n) || n <= 0) return fallback
  const d = new Date(seconds ? n * 1000 : n)
  return Number.isNaN(d.getTime()) ? fallback : d.toLocaleString(locale, localeOptions)
}
