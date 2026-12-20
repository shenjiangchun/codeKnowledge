/** 工作台：跨项目聚合的技术债待办与 SDD 自动修复运行。 */

export type Severity = 'P0' | 'P1' | 'P2'
/**
 * VANISHED（已消失，2026-12-20）：最新一轮来源产出里已经没有这条待办，同步时自动转过来——
 * 不计入未完成、保留历史、可以恢复；对应的团队 issue 一并关闭。
 */
export type ItemStatus = 'NEW' | 'RUNNING' | 'WAITING' | 'DONE' | 'FAILED' | 'IGNORED' | 'VANISHED'
export type ItemSource = 'log' | 'arch_ai' | 'arch_rule'
/**
 * INVALID（待办不成立）：证据阶段核实后这条待办不成立（类仍在用、误报等），运行到此为止，
 * 待办置为已忽略并写明理由；不是失败，不给「继续」。
 */
export type RunStatus = 'RUNNING' | 'WAITING_CONFIRM' | 'QUEUED' | 'DONE' | 'FAILED' | 'ABORTED' | 'INTERRUPTED' | 'INVALID'

/** 立即聚合的返回： vanished = 这一轮转为已消失的条数，reappeared = 之前消失、这一轮又出现并恢复的条数 */
export interface WorkbenchSyncResult {
  logItems: number
  archItems: number
  created: number
  vanished?: number
  reappeared?: number
}

export interface WorkbenchSummary {
  total: number
  open: number
  running: number
  waiting: number
  done: number
  failed: number
  ignored: number
  /** 已消失的待办数（不计入 open）。和 open / done 一样：后端是 long，到前端实际是字符串，只用来展示 */
  vanished?: number
  p0: number
  p1: number
  p2: number
  cleared7d: number
  /** 排队中的修复运行数（待办仍是 NEW，单独计） */
  queued: number
  byProject: Record<string, { total?: number; done?: number; open?: number }>
}

export interface WorkbenchItem {
  id: number
  itemKey: string
  source: ItemSource
  projectPath: string
  title: string
  location: string | null
  severity: Severity
  status: ItemStatus
  confidence: string | null
  chainStatus: string | null
  why: string | null
  suggestion: string | null
  evidenceJson: string | null
  sourceRefJson: string | null
  occurrenceCount: number
  firstSeenAt: number
  lastSeenAt: number
  currentRunId: number | null
  trend?: number[]
  /** 关闭理由：已消失时是「最新快照里已不存在」的说明，已忽略时是人工忽略或不成立的原因 */
  closeReason?: string | null
  /** 人工恢复过的已消失待办：之后再同步不会再次自动判为消失 */
  manualKeep?: boolean
}

export interface WorkbenchFixRun {
  id: number
  itemKey: string
  sessionUuid: string
  projectPath: string
  status: RunStatus
  currentStage: string | null
  stageIndex: number
  iteration: number
  chosenOption: string | null
  pushRequested: boolean
  worktreePath: string | null
  branchName: string | null
  commitHash: string | null
  pushed: boolean
  errorMessage: string | null
  createdAt: number
  updatedAt: number
}

export interface WorkbenchStageDef {
  index: number
  key: string
  label: string
  hint: string
}

export interface FixRunDetail extends WorkbenchFixRun {
  stages: WorkbenchStageDef[]
  checkpoints: Record<string, unknown>
  logTail: string[]
}

export interface ProposalOption {
  id: string
  title: string
  summary: string
  risk: 'low' | 'medium' | 'high'
  effort: string
  touchedFiles: number
}
