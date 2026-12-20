package com.huawei.hisi.workbench.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一次 SDD 自动修复运行（{@code workbench_fix_run} 一行）。
 *
 * <p>与待办一对一（同一待办同时只允许一个活跃运行）。事件与阶段产物写在
 * {@code agent_event}（复用工作流的 SSE 推流与回放），这里只存状态机需要的字段。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkbenchFixRun {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_WAITING_CONFIRM = "WAITING_CONFIRM";
    /** 在途修复已满时创建，等一个执行槽位空出来后按先来后到启动 */
    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_ABORTED = "ABORTED";
    /** 后端重启时仍在 RUNNING 的运行：等待手动继续 */
    public static final String STATUS_INTERRUPTED = "INTERRUPTED";
    /** 证据阶段判定待办不成立（2026-12-20 拍板）：不是修复失败，待办已置为已忽略并写明理由；不可重试 */
    public static final String STATUS_INVALID = "INVALID";
    /** INVALID 运行的错误信息（也是待办的关闭理由）以它开头；启动时的历史订正按它识别旧口径的失败运行 */
    public static final String INVALID_REASON_PREFIX = "待办不成立";

    private Long id;
    private String itemKey;
    /** SSE 与接口用的会话 UUID */
    private String sessionUuid;
    /** agent_session.id：事件挂在它下面 */
    private Long sessionId;
    private String projectPath;
    private String status;
    private String currentStage;
    private int stageIndex;
    private int iteration;
    /** 方案确认时选定的选项（A/B/C） */
    private String chosenOption;
    /** 用户确认时勾选了推送（受全局 push-enabled 约束） */
    private boolean pushRequested;
    private String worktreePath;
    private String branchName;
    /** 修复分支创建时的基线分支（worktree 从它分出）。E2E 阶段的合入分析用它做 diff 目标。 */
    private String baseBranch;
    private String commitHash;
    private boolean pushed;
    private String errorMessage;
    /** 发起修复的用户名（P0-2 待确认中心按归属过滤；存量行可能为空，视为管理员级） */
    private String createdBy;
    private Long createdAt;
    private Long updatedAt;

    public boolean isActive() {
        return STATUS_RUNNING.equals(status) || STATUS_WAITING_CONFIRM.equals(status) || STATUS_QUEUED.equals(status);
    }
}
