package com.huawei.hisi.workbench.intranet.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 企业内网平台问题的平台无关中间表示。
 *
 * <p>适配器子类从内网平台拉取原始数据后统一转成该 DTO，再由
 * {@link com.huawei.hisi.workbench.intranet.AbstractIntranetPlatformAdapter#toWorkbenchItem}
 * 映射成工作台待办。{@code rawJson} 保留平台原始报文，便于排查映射问题。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IntranetIssue {

    /** 平台唯一标识（= 适配器的 platformKey()）。 */
    private String platformKey;

    /** 平台侧唯一 ID（用于生成稳定的 itemKey）。 */
    private String externalId;

    /** 所属项目路径（工作台待办的 projectPath）。 */
    private String projectPath;

    /** 问题标题。 */
    private String title;

    /** 代码位置，如 {@code com.example.controller.UserController#getUser}。 */
    private String location;

    /** 严重度，平台原值；映射时归一化为 P0/P1/P2。 */
    private String severity;

    /** 置信度，平台原值；映射时归一化为 high/medium/low。 */
    private String confidence;

    /** 为什么重要 / 根因。 */
    private String why;

    /** 修复建议。 */
    private String suggestion;

    /** 证据条目列表的 JSON 数组（与 workbench_item.evidence_json 同构）。 */
    private String evidenceJson;

    /** 平台侧来源引用（如工单链接/页面 ID），写入 source_ref_json 的 ref 字段。 */
    private String sourceRefJson;

    /** 首次发现时间（epoch 秒）。 */
    private Long firstSeenAt;

    /** 最近出现时间（epoch 秒）。 */
    private Long lastSeenAt;

    /** 平台原始报文留底（JSON 字符串），排查用，不落 workbench_item 表。 */
    private String rawJson;
}
