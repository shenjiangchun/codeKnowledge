/**
 * 智能体任务的状态口径（v7 试用 P24 / F17）。
 *
 * 后端状态机（RuntimeRepository）：queued → dispatched → running → succeeded | failed | cancelled，
 * waiting_local_directory 是可选的中间态。以后端 TaskRow.status 为准，这里只负责
 * 「能不能取消 / 能不能重试 / 界面上叫什么」这几件纯判断，首页、issue 抽屉、任务会话页共用一份。
 */
export interface TaskLike {
  status: string
  /** 已请求取消、运行时还没停下来的过渡态 */
  cancelRequested?: boolean
  failureReason?: string | null
}

/** 界面上显示的任务状态（统一叫法：排队中 / 运行中 / 成功 / 失败 / 已取消） */
const LABELS: Record<string, string> = {
  queued: '排队中',
  dispatched: '排队中',
  running: '运行中',
  waiting_local_directory: '等待代码目录',
  succeeded: '成功',
  done: '成功',
  failed: '失败',
  cancelled: '已取消',
  canceled: '已取消',
}

const TAG_TYPES: Record<string, 'info' | 'primary' | 'success' | 'danger' | 'warning'> = {
  queued: 'info',
  dispatched: 'info',
  running: 'primary',
  waiting_local_directory: 'warning',
  succeeded: 'success',
  done: 'success',
  failed: 'danger',
  cancelled: 'info',
  canceled: 'info',
}

function normalize(status: string | null | undefined): string {
  return String(status ?? '').trim().toLowerCase()
}

export function taskStatusLabel(status: string | null | undefined): string {
  const key = normalize(status)
  return LABELS[key] ?? (key || '未知')
}

export function taskStatusTagType(status: string | null | undefined): 'info' | 'primary' | 'success' | 'danger' | 'warning' {
  return TAG_TYPES[normalize(status)] ?? 'info'
}

/** 还没结束的任务（排队中、运行中）：首页「进行中的任务」、抽屉里的轮询都看这个。 */
export function isTaskActive(status: string | null | undefined): boolean {
  const key = normalize(status)
  return key === 'queued' || key === 'dispatched' || key === 'running' || key === 'waiting_local_directory'
}

/** 排队中和运行中的任务可以取消；已经请求过取消的不重复给按钮。 */
export function canCancelTask(task: TaskLike): boolean {
  return isTaskActive(task.status) && !task.cancelRequested
}

/** 失败和已取消的任务可以重新排队。 */
export function canRetryTask(task: TaskLike): boolean {
  const key = normalize(task.status)
  return key === 'failed' || key === 'cancelled' || key === 'canceled'
}

/** 进度（0–100）：后端可能给数字、数字字符串或空；拿不到时返回 null，界面不画进度条。 */
export function taskProgress(task: { progress?: unknown }): number | null {
  if (task.progress === null || task.progress === undefined || task.progress === '') return null
  const n = Number(task.progress)
  if (!Number.isFinite(n)) return null
  return Math.min(100, Math.max(0, Math.round(n)))
}

/**
 * 排队中的任务为什么还没开始（v7 试用 P24：排队中的任务没有原因）。
 * 首页和 issue 抽屉里排在「排队中」旁边的一句话；不是排队态返回空串。
 * 后端在任务行上给了 queueReason（按智能体并发、执行位置在不在线、平台满了没算出来的）就直接用；
 * 老后端没给时才按 runtimeName 推断：null = 平台内置运行时。
 */
export function queuedTaskHint(
  task: { status: string; stageLabel?: string | null; cancelRequested?: boolean; queueReason?: string | null },
  runtimeName: string | null,
): string {
  const key = normalize(task.status)
  if (key === 'dispatched') return task.cancelRequested ? '已请求取消，等执行位置停下' : '执行位置已接单，正在启动'
  if (key !== 'queued') return ''
  if (task.cancelRequested) return '已请求取消，等执行位置停下'
  if (task.queueReason && task.queueReason.trim()) return task.queueReason.trim()
  if (runtimeName) {
    return `排队中：等执行位置「${runtimeName}」接单（它离线或正忙时会一直排着，可以取消）`
  }
  return '排队中：等平台内置运行时空闲后开始（前面的任务先跑），不想等可以取消'
}
