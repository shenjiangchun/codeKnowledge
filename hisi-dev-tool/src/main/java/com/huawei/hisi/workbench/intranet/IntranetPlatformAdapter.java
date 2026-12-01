package com.huawei.hisi.workbench.intranet;

import com.huawei.hisi.workbench.intranet.model.IntranetIssue;
import com.huawei.hisi.workbench.model.WorkbenchItem;

import java.util.List;

/**
 * 企业内网平台接入契约 —— 工作台第三条待办来源的抽象接口。
 *
 * <p>接入一个新内网平台 = 新建一个实现本接口的子类（建议继承
 * {@link AbstractIntranetPlatformAdapter} 只实现平台相关部分），
 * 注册为 Spring Bean 后由 {@link IntranetPlatformRegistry} 自动发现。</p>
 *
 * <p>当前环境无法确认内网平台协议/鉴权/数据格式，本契约只定义边界：
 * 拉取（fetchIssues）、映射（sync）、连通性自检（testConnection）、
 * 状态回写（pushStatus，默认 no-op）。真实平台确认后补子类即可。</p>
 */
public interface IntranetPlatformAdapter {

    /** 平台唯一标识（itemKey 前缀、配置 key、注册表 key 共用）。 */
    String platformKey();

    /** 平台展示名（日志与注册表接口用）。 */
    String displayName();

    /** 是否启用（全局开关 + 本平台配置开关同时满足）。 */
    boolean isEnabled();

    /** 从内网平台拉取问题列表（平台全量，问题自带 projectPath）。 */
    List<IntranetIssue> fetchIssues();

    /**
     * 拉取并映射为工作台待办（模板方法，基类实现；子类通常不用覆盖）。
     * 未启用时返回空列表。
     */
    List<WorkbenchItem> sync();

    /** 连通性自检：能触达平台鉴权成功返回 true；失败说明原因由日志承担。 */
    boolean testConnection();

    /**
     * 待办状态回写平台（如已清零/已忽略）。留待真实平台确认协议后覆盖；
     * 默认 no-op，保证契约在未确认环境下的完整性。
     */
    default void pushStatus(WorkbenchItem item) {
        // 默认不回写：内网平台协议未确认
    }
}
