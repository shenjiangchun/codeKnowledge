/**
 * Type definitions for the Requirement Analysis Master (RAM) Phase-1 frontend.
 */

/**
 * RAM 会话状态。
 *
 * 前后端状态映射:
 * - idle (前端独有，会话未启动)
 * - running -> RUNNING
 * - clarify -> WAITING_CLARIFY
 * - confirm -> WAITING_HITL
 * - completed -> DONE
 * - error -> FAILED
 * - aborted -> ABORTED
 */
export type RamStatus = 'idle' | 'running' | 'clarify' | 'confirm' | 'completed' | 'error' | 'aborted'

/**
 * A single event streamed from {@code GET /api/ram/sessions/{sid}/stream}.
 *
 * The {@code type} string covers both the persisted {@code agent_event.type}
 * enum (USER_MSG / ASSISTANT_DELTA / TOOL_USE / TOOL_RESULT / CHECKPOINT /
 * CLARIFY_REQ / CLARIFY_RES / HITL_REQ / HITL_RES / ERROR) and synthetic
 * lifecycle markers emitted by the controller (RUN_COMPLETED / RUN_FAILED /
 * RUN_ABORTED / CLARIFY_REQUIRED).
 */
export interface RamEvent {
  readonly seq: number
  readonly type: string
  readonly payload: Readonly<Record<string, unknown>>
}

/**
 * Schema for a clarify-required interrupt. The orchestrator emits an array of
 * open-ended questions; future versions may add JSON-Schema structure here.
 */
export interface ClarifySchema {
  readonly nodeName?: string
  readonly questions: readonly string[]
}

export interface RamCostSnapshot {
  readonly tokens: number
  readonly usd: number
}

export interface StartSessionResponse {
  readonly sessionId: string
}

export interface ClarifyResponse {
  readonly accepted: boolean
  readonly nextSeq: number
  readonly status?: string
  readonly hitlPayload?: {
    readonly nodeName: string
    readonly output: Readonly<Record<string, unknown>>
  }
}

export interface ResumeResponse {
  readonly resumed: boolean
}

export interface AbortResponse {
  readonly aborted: boolean
}

/**
 * Schema for a node-confirmation interrupt (HITL_REQ). The frontend receives
 * this when the orchestrator pauses after a node completes, waiting for user
 * approval before proceeding to the next node.
 */
export interface HitlSchema {
  readonly nodeName: string
  readonly output: Readonly<Record<string, unknown>>
}

export interface ConfirmResponse {
  readonly accepted: boolean
  readonly nextSeq: number
}

/**
 * 项目现状报告里的「图谱新鲜度」：报告读的图谱是哪次构建的、对应哪个提交，和代码当前提交对不对得上。
 * 报告里没有这个字段的（旧报告）不显示提示。字段都是后端 ProjectOverviewNode 给的原样数据。
 */
export interface GraphFreshness {
  /** 一两句中文结论，页面上原样展示 */
  readonly summary?: string | null
  readonly graph_commit?: string | null
  readonly graph_branch?: string | null
  /** 图谱构建时间（ISO 格式）；图谱没记录时为 null */
  readonly graph_generated_at?: string | null
  readonly code_commit?: string | null
  /** 代码当前提交的时间（后端已经格式化好） */
  readonly code_commit_time?: string | null
  /** 图谱里有几个类在源码里已经不存在 */
  readonly stale_classes?: number | null
  readonly stale_examples?: readonly string[] | null
  /** 源码扫描适不适用（不是 Java / Kotlin 仓库时不适用，判断不了类是否还存在） */
  readonly source_scan_applicable?: boolean | null
}
