package com.huawei.hisi.workbench.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 工作台里的一条待办：一条日志 issue 或一条架构 issue 的聚合视图。
 * {@code itemKey} 由来源决定，聚合同步时按它 upsert，用户的状态决定不会被覆盖。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkbenchItem {

    /** 待办来源。 */
    public static final String SOURCE_LOG = "log";
    public static final String SOURCE_ARCH_RULE = "arch_rule";
    public static final String SOURCE_ARCH_AI = "arch_ai";
    /** 企业内网平台来源（平台归属写在 source_ref_json.platformKey）。 */
    public static final String SOURCE_INTRANET = "intranet";

    /** 待办状态。 */
    public static final String STATUS_NEW = "NEW";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_WAITING = "WAITING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_IGNORED = "IGNORED";
    /** 最新一轮来源产出里已经没有这条待办（同步时自动转入）：不计未完成、保留历史、可恢复。 */
    public static final String STATUS_VANISHED = "VANISHED";

    private Long id;
    private String itemKey;
    private String source;
    private String projectPath;
    private String title;
    /** 代码位置，如 {@code com.example.controller.UserController#getUser} */
    private String location;
    /** P0 / P1 / P2 */
    private String severity;
    private String status;
    /** high / medium / low */
    private String confidence;
    /** 证据强度：日志报告沿用 v2 的因果链状态；架构问题用智能体的判定 */
    private String chainStatus;
    /** 为什么重要 / 根因 */
    private String why;
    private String suggestion;
    /** 证据条目列表的 JSON 数组 */
    private String evidenceJson;
    /** 来源引用的 JSON：报告 ID / 快照 ID / 会话，用于跳回原始页面 */
    private String sourceRefJson;
    private Integer occurrenceCount;
    private Long firstSeenAt;
    private Long lastSeenAt;
    private Long currentRunId;
    /** 关闭理由（已消失 / 证据阶段判不成立）：给用户看这条待办为什么不再等着处理；恢复时清空 */
    private String closeReason;
    /** 已消失的待办被人工恢复过：之后的同步不再自动把它转回「已消失」（来源再次出现时清除） */
    private Boolean manualKeep;
    private Long createdAt;
    private Long updatedAt;
}
