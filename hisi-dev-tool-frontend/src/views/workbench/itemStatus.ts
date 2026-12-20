/**
 * 工作台待办的状态规则（2026-12-20 最终轮 A / B）：
 * - 已消失（VANISHED）：最新一轮来源产出里已经没有这条待办，同步时自动转过来，不计入未完成，可以恢复；
 * - 已忽略（IGNORED）：人工忽略，或证据阶段核实「待办不成立」后自动忽略。
 * 两种都不默认列在待办里，但要在状态筛选里能找到、能恢复。
 */
import type { WorkbenchSyncResult } from '@/types/workbench'

export const STATUS_LABEL: Record<string, string> = {
  NEW: '待处理', RUNNING: '修复中', WAITING: '待你确认', DONE: '已清零', FAILED: '失败', IGNORED: '已忽略',
  VANISHED: '已消失',
}

/** 不计入未完成、默认不列的状态。 */
export const CLOSED_STATUSES: readonly string[] = ['IGNORED', 'VANISHED']

export function isClosed(status: string): boolean {
  return CLOSED_STATUSES.includes(status)
}

/** 待办列表里这一行要不要显示：已关闭的只在状态筛选正好选中它时显示。 */
export function rowVisible(status: string, statusFilter: string): boolean {
  return !isClosed(status) || statusFilter === status
}

/** 状态筛选下拉的选项（顺序即显示顺序）。 */
export const STATUS_FILTER_OPTIONS: { value: string; label: string }[] = [
  { value: 'NEW', label: '待处理' },
  { value: 'RUNNING', label: '修复中' },
  { value: 'WAITING', label: '待你确认' },
  { value: 'DONE', label: '已清零' },
  { value: 'FAILED', label: '失败' },
  { value: 'IGNORED', label: '已忽略' },
  { value: 'VANISHED', label: '已消失' },
]

/**
 * 「立即聚合」之后给人的那句话。消失 / 重新出现的条数是这一轮里最需要人知道的变化，
 * 有这类变化时提示停留更久。
 */
export function syncNotice(result: WorkbenchSyncResult): { message: string; duration: number } {
  const changes = [
    result.vanished ? `${result.vanished} 项在最新产出里已不存在、转为已消失` : '',
    result.reappeared ? `${result.reappeared} 项重新出现、已恢复为待处理` : '',
  ].filter(Boolean).join('，')
  return {
    message: `聚合完成：日志 ${result.logItems} 条，架构 ${result.archItems} 条，新增 ${result.created} 项${changes ? `；${changes}` : ''}`,
    duration: changes ? 8000 : 3000,
  }
}
