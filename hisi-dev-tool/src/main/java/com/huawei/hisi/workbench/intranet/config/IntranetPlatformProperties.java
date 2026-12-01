package com.huawei.hisi.workbench.intranet.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 内网平台接入配置（workbench.intranet.*）。
 *
 * <p>结构镜像 {@code llm.gateway} 的 map-of-channels：一个全局总开关 +
 * 每平台一段配置（base-url / token 走环境变量占位 / 超时 / 平台开关）。
 * 默认全关——环境未确认前运行态零行为变化。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "workbench.intranet")
public class IntranetPlatformProperties {

    /** 全局开关：false 时所有平台视为未启用。 */
    private boolean enabled = false;

    /** platformKey → 平台配置。 */
    private Map<String, Platform> platforms = new HashMap<>();

    @Data
    public static class Platform {

        /** 本平台开关。 */
        private boolean enabled = false;

        /** 展示名。 */
        private String displayName;

        /** 平台 HTTP base-url（不含路径）。 */
        private String baseUrl;

        /** 平台令牌/AppKey（敏感，只从环境变量占位注入，不落默认值）。 */
        private String token;

        /** 连接超时（毫秒）。 */
        private long connectTimeoutMs = 3000;

        /** 读超时（毫秒）。 */
        private long readTimeoutMs = 10000;
    }
}
