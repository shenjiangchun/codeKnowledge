/**
 * 智能体任务的状态口径（v7 试用 P24 / F17）。
 *
 * 后端状态机（RuntimeRepository）：queued → dispatched → running → succeeded | failed | cancelled，
 * waiting_local_directory 是可选的中间态；waiting_decision 是停在人工门上等人拍板（最终轮 #9：
 * 以前这一轮直接记「成功」，卡片上看着像做完了，其实方案还等人确认）。以后端 TaskRow.status 为准，
 * 这里只负责「能不能取消 / 能不能重试 / 界面上叫什么 / 人工门上怎么标」这几件纯判断，
 * 首页、issue 抽屉、任务会话页共用一份。
 */
export interface TaskLike {
  status: string
  /** 已请求取消、运行时还没停下来的过渡态 */
  cancelRequested?: boolean
  failureReason?: string | null
}

/** 界面上显示的任务状态（统一叫法：排队中 / 运行中 / 等待决策 / 成功 / 失败 / 已取消） */
const LABELS: Record<string, string> = {
  queued: '排队中',
  dispatched: '排队中',
  running: '运行中',
  waiting_local_directory: '等待代码目录',
  waiting_decision: '等待决策',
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
  waiting_decision: 'warning',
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

/**
 * 还没结束的任务（排队中、运行中、等待决策）：首页「进行中的任务」、抽屉里的轮询都看这个。
 * 等待决策也算没结束——人在评论里回复之后任务才会往下走，页面得接着轮询才能看到。
 */
export function isTaskActive(status: string | null | undefined): boolean {
  const key = normalize(status)
  return key === 'queued' || key === 'dispatched' || key === 'running' || key === 'waiting_local_directory'
    || key === 'waiting_decision'
}

/** 停在人工门上等人拍板（回复「确认」或驳回意见）。 */
export function isWaitingDecision(status: string | null | undefined): boolean {
  return normalize(status) === 'waiting_decision'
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

/** 到过人工门的任务卡片上要用的几个字段 */
export interface GateTaskLike {
  status: string
  /** 后端在拍过板的任务上给的标记：stageLabel 是「方案已确认 / 方案已驳回 / 决策人追问 · 后续见任务 #N」 */
  decision?: boolean
  stageLabel?: string | null
  cancelRequested?: boolean
}

/**
 * 人工门相关的任务在卡片上挂的那句话（最终轮 #9）；和人工门无关的任务返回空串。
 * - 已经被更新的方案取代的（这条 Issue 上后来又出过方案）：「已被新方案取代」
 * - 还在等人拍板：「等你决策 · 回复「确认」对它生效」
 * - 拍过板的：结论本身（方案已确认 / 方案已驳回 / 决策人追问），不再笼统地叫「成功」
 *
 * @param superseded 这条 Issue 上有没有比它更新的、也到过人工门的任务
 */
export function gateBadge(task: GateTaskLike, superseded: boolean): string {
  const key = normalize(task.status)
  if (key === 'waiting_decision') {
    if (superseded) return '已被新方案取代'
    return task.cancelRequested ? '等待决策 · 已请求取消' : '等你决策 · 回复「确认」对它生效'
  }
  if (!task.decision || !task.stageLabel) return ''
  if (superseded) return '已被新方案取代'
  return task.stageLabel.split(' · ')[0].trim()
}

/** 到过人工门的任务（还在等、或已经拍过板）：列表里按它们判断谁被谁取代 */
export function reachedGate(task: GateTaskLike): boolean {
  return normalize(task.status) === 'waiting_decision' || task.decision === true
}

/** 任务卡片上「最近活动」要用的字段（后端在任务行上给；老后端没有这些字段） */
export interface ActivityLike {
  status: string
  lastActivityAt?: number | string | null
  idleSeconds?: number | string | null
  lastMessage?: string | null
  stepsInStage?: number | string | null
  stuck?: boolean
}

export interface TaskActivity {
  /** stuck：运行中且很久没有新进展；quiet：后端没给活动信息；ok：正常 */
  level: 'stuck' | 'ok' | 'quiet'
  /** 卡片上的一行字；quiet 时为空串 */
  text: string
}

/** 多长时间以前：刚刚 / N 分钟前 / N 小时前 */
export function agoText(seconds: number): string {
  if (seconds < 60) return '刚刚'
  if (seconds < 3600) return `${Math.floor(seconds / 60)} 分钟前`
  return `${Math.floor(seconds / 3600)} 小时前`
}

function toNumber(value: number | string | null | undefined): number | null {
  if (value === null || value === undefined || value === '') return null
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

/**
 * 任务卡片上的「最近活动」那一行（最终轮 #12）：回归阶段一跑十几分钟，卡片上只有「运行中」，
 * 看不出是在干活还是卡死了。后端给了最近活动时间、本阶段步数和最近一条过程说明，
 * 超过阈值没有新进展时 stuck=true。
 */
export function taskActivity(task: ActivityLike): TaskActivity {
  const key = normalize(task.status)
  if (key === 'waiting_decision') {
    // P8 修复（2026-12-22）：决策协议与智能体评论一致（「确认 A / 驳回：原因 / 追问：问题」），
    // 以前这里只说「回复『确认』」，和智能体要求的「确认 A」对不上（m2 体验轮：文案不一致）
    return { level: 'ok', text: '等你拍板：在评论里回复「确认 A」继续；「驳回：原因」重出方案；「追问：问题」补充说明' }
  }
  const idle = toNumber(task.idleSeconds)
  const lastAt = toNumber(task.lastActivityAt)
  const idleSeconds = idle ?? (lastAt != null && lastAt > 0 ? Math.max(0, Math.floor(Date.now() / 1000) - lastAt) : null)
  const steps = toNumber(task.stepsInStage)
  const lastMessage = (task.lastMessage ?? '').trim()
  if (idleSeconds === null && !lastMessage && steps === null) {
    return { level: 'quiet', text: '' }
  }
  const parts: string[] = []
  if (idleSeconds !== null) parts.push(`最近活动：${agoText(idleSeconds)}`)
  if (steps !== null && steps > 0 && (key === 'running' || key === 'dispatched')) parts.push(`本阶段 ${steps} 步`)
  if (task.stuck && key === 'running') {
    const last = lastMessage ? `（最近一条：${lastMessage}）` : ''
    return {
      level: 'stuck',
      text: `可能卡住：已经 ${elapsedText(idleSeconds ?? 0)}没有新进展${last}。可以再等一会，或在「会话」页看它停在哪一步。`,
    }
  }
  const text = parts.join(' · ')
  return { level: 'ok', text: lastMessage ? (text ? `${text}｜${lastMessage}` : lastMessage) : text }
}

/** 过了多久（不带「前」字）：不到 1 分钟 / N 分钟 / N 小时 */
export function elapsedText(seconds: number): string {
  if (seconds < 60) return '不到 1 分钟'
  if (seconds < 3600) return `${Math.floor(seconds / 60)} 分钟`
  return `${Math.floor(seconds / 3600)} 小时`
}
