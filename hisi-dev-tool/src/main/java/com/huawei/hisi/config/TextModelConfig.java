package com.huawei.hisi.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 自然语言生成模型（Text/Chat）统一配置
 * 替代原来 ZhipuConfig 中的 text-model 部分。
 * 支持任意 OpenAI 兼容的 /chat/completions 端点。
 */
@Configuration
@ConfigurationProperties(prefix = "text-model")
@Data
public class TextModelConfig {

    /** API 密钥 */
    private String apiKey;

    /** API 基础 URL（需以 /v1 或 /v4 等版本路径结尾，不含 /chat/completions） */
    private String baseUrl = "https://open.bigmodel.cn/api/paas/v4";

    /** 模型名称 */
    private String model = "glm-4-flash";

    /** 多模态/Vision 模型名称（如 glm-4v-flash），不配置则使用 model 字段 */
    private String visionModel;

    /** 温度参数 */
    private double temperature = 0.1;

    /** 最大 Token 数 */
    private int maxTokens = 200;

    /** HTTP 请求超时（毫秒） */
    private int timeout = 30000;

    /** 429 限流时最大重试次数 */
    private int maxRetries = 3;

    /** 重试基础延迟（毫秒），实际延迟 = baseDelay × 2^retryCount。
     *  限流准入由进程内 LLM 网关（llm.gateway）统一控制，这里只覆盖偶发抖动。 */
    private long retryBaseDelayMs = 5000;

    /** 批量描述生成时的最大 Token 数（默认 2048，0 表示不启用批量专用值，回退 maxTokens） */
    private int batchMaxTokens = 0;

    /** 批量描述分片：每块条目上限（2026-12-17 真实场景 demo 校准：15 条以上错位率显著上升） */
    private int batchMaxItems = 15;

    /** 批量描述分片：每块字符上限（≈10k token 安全区；Java 代码实测 ~4 字符/token） */
    private int batchMaxChars = 30000;

    /** 批量 prompt 中单个方法体的截断上限（与单条路径 MAX_METHOD_BODY_LENGTH 对齐） */
    private int batchBodyCap = 2000;

    /** 批量调用 429/5xx 退避基础延迟（毫秒）。上游免费档实测 75-90s 节拍仍频繁 429，
     *  5s 级退避完全无效；批量任务默认 60s 起步。 */
    private long batchRetryBaseDelayMs = 60000;

    /** 批量描述重复率阈值：对齐后重复描述占比超过该值视为质量退化，触发重分片 */
    private double batchDupThreshold = 0.3;

    /** JSON 输出策略: auto | json-mode | prompt-only */
    private String jsonOutputStrategy = "auto";
}
