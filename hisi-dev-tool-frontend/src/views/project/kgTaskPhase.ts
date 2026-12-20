/**
 * 建图任务在「运行中」时到底在跑什么（最终轮 #17，2026-12-20）。
 *
 * 图谱主体建完后任务并不算完：还要等语义向量、再跑架构现状聚合，这几分钟里做的诊断读到的现状并不完整。
 * 以前主体一建完就标「已完成」。现在任务一直显示运行中，并用 currentStep 写明当前阶段，这里把它变成人话。
 */
export type KgTaskLike = { status?: string | null; currentStep?: string | null }

/** 悬停提示里的整句 */
export function kgRunningText(currentStep?: string | null): string {
  const step = (currentStep ?? '').trim()
  if (!step) return '正在生成知识图谱…'
  return `图谱主体已建完，正在${step}…（这一步做完之前，诊断读到的现状还不完整）`
}

/** 窄列里的短说法（列宽约 120px，只放得下三四个字） */
export function kgRunningShortText(currentStep?: string | null): string {
  const step = (currentStep ?? '').trim()
  if (!step) return '生成中'
  if (step.includes('聚合')) return '聚合中'
  if (step.includes('向量')) return '向量化'
  if (step.includes('重连')) return '收尾中'
  return '生成中'
}

/** 一个任务行上显示用的文字：不是运行中就返回空串 */
export function kgTaskPhaseText(task: KgTaskLike, compact = false): string {
  if (task.status !== 'RUNNING') return ''
  return compact ? kgRunningShortText(task.currentStep) : kgRunningText(task.currentStep)
}
