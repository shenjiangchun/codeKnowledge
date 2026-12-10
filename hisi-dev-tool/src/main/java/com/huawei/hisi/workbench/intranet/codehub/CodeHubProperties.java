package com.huawei.hisi.workbench.intranet.codehub;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * CodeHub 接入配置（codehub.*）。敏感 token 只从环境变量占位注入（CODEHUB_TOKEN），不落默认值。
 */
@Data
@Component
@ConfigurationProperties(prefix = "codehub")
public class CodeHubProperties {

    /** 总开关：false 时客户端视为未配置（交付阶段跳过推送）。 */
    private boolean enabled = false;

    /** CodeHub HTTP base-url（GitLab 兼容 API 根，如 http://codehub.example.com）。 */
    private String baseUrl;

    /** 平台令牌（PRIVATE-TOKEN 头；只从环境变量注入）。 */
    private String token;

    /** 默认目标分支（建 MR 用）。 */
    private String defaultTargetBranch = "master";

    private long connectTimeoutMs = 3000;
    private long readTimeoutMs = 10000;
}
