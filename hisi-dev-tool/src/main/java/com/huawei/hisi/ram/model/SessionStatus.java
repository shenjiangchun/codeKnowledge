package com.huawei.hisi.ram.model;

/**
 * Lifecycle states for a Requirement Analysis Master (RAM) session.
 */
public enum SessionStatus {
    RUNNING,
    WAITING_CLARIFY,
    WAITING_HITL,
    /** 分析已完整产出、等人确认结论（合入分析用；确认后 DONE，驳回带反馈重跑） */
    WAITING_CONFIRM,
    PAUSED,
    DONE,
    FAILED,
    ABORTED,
    ARCHIVED
}
