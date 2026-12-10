package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 4 级模型上下文窗口与最大输出自动探测单测。
 */
@DisplayName("ModelCapabilityResolver 4-tier auto-probe")
class ModelCapabilityResolverTest {

    @Test
    @DisplayName("Tier 1：显式配置优先于网关与本地目录")
    void explicitConfigWins() {
        ModelCapabilityResolver resolver = new ModelCapabilityResolver(256_000, 48_000, 65_536, 1_000, "");
        ModelCapabilityResolver.Capabilities cap = resolver.resolve("http://127.0.0.1:1", "any-model", null);

        assertThat(cap.contextWindow()).isEqualTo(256_000);
        assertThat(cap.maxTokens()).isEqualTo(48_000);
        assertThat(cap.source()).isEqualTo("config");
    }

    @Test
    @DisplayName("Tier 2：网关 /v1/models 返回窗口与输出字段时直接采用，并按 maxTokensCap 封顶")
    void gatewayMetadataIsParsedAndCapped() {
        ModelCapabilityResolver resolver = new ModelCapabilityResolver(0, 0, 65_536, 1_000, "") {
            @Override
            String fetchModelsJson(String url) {
                return """
                        {"data":[
                          {"id":"other","context_length":32768,"max_output_tokens":4096},
                          {"id":"my-reasoning-model","context_length":200000,"max_output_tokens":128000}
                        ]}
                        """;
            }
        };

        ModelCapabilityResolver.Capabilities cap = resolver.resolve("http://gw.internal:8888", "my-reasoning-model", null);

        assertThat(cap.contextWindow()).isEqualTo(200_000);
        assertThat(cap.maxTokens()).isEqualTo(65_536);
        assertThat(cap.source()).contains("gateway:/v1/models");
    }

    @Test
    @DisplayName("Tier 3：网关 /v1/models 不返窗口字段（真机网关形态）→ 自动回退 pi 内置目录并剥离网关别名后缀")
    void gatewayWithoutLimitsFallsBackToPiCatalogWithNormalizedMatch(@TempDir Path installDir) throws Exception {
        Path dataDir = installDir.resolve("node_modules/@earendil-works/pi-ai/dist/providers/data");
        Files.createDirectories(dataDir);
        Files.writeString(dataDir.resolve("deepseek.json"), """
                {"openai-completions":{"chat:deepseek-v4-pro":{
                  "id":"deepseek-v4-pro",
                  "contextWindow":1000000,
                  "maxTokens":384000
                }}}
                """, StandardCharsets.UTF_8);

        ModelCapabilityResolver resolver = new ModelCapabilityResolver(0, 0, 65_536, 1_000, "") {
            @Override
            String fetchModelsJson(String url) {
                return """
                        {"data":[
                          {"id":"deepseek-v4-pro-cc","display_name":"deepseek-v4-pro-cc","type":"model"},
                          {"id":"ByteDance-deepseek-v4-pro","display_name":"ByteDance-deepseek-v4-pro","type":"model"}
                        ]}
                        """;
            }
        };

        ModelCapabilityResolver.Capabilities cc = resolver.resolve("http://gw.internal:8888", "deepseek-v4-pro-cc", installDir);
        assertThat(cc.contextWindow()).isEqualTo(1_000_000);
        assertThat(cc.maxTokens()).isEqualTo(65_536);
        assertThat(cc.source()).contains("pi-catalog:deepseek-v4-pro");

        ModelCapabilityResolver.Capabilities bd = resolver.resolve("http://gw.internal:8888", "ByteDance-deepseek-v4-pro", installDir);
        assertThat(bd.contextWindow()).isEqualTo(1_000_000);
        assertThat(bd.maxTokens()).isEqualTo(65_536);
        assertThat(bd.source()).contains("pi-catalog:deepseek-v4-pro");
    }

    @Test
    @DisplayName("Tier 4：网关不可达且目录无匹配 → 回退安全基线 128000 / 32768（不再卡死在 16384）")
    void unknownModelFallsBackToSafeBaseline(@TempDir Path emptyInstallDir) {
        ModelCapabilityResolver resolver = new ModelCapabilityResolver(0, 0, 65_536, 500, "") {
            @Override
            String fetchModelsJson(String url) {
                throw new RuntimeException("connection refused");
            }
        };

        ModelCapabilityResolver.Capabilities cap = resolver.resolve("http://unreachable:1", "totally-custom-model", emptyInstallDir);

        assertThat(cap.contextWindow()).isEqualTo(ModelCapabilityResolver.DEFAULT_CONTEXT_WINDOW);
        assertThat(cap.maxTokens()).isEqualTo(ModelCapabilityResolver.DEFAULT_MAX_TOKENS);
        assertThat(cap.source()).contains("fallback");
    }

    @Test
    @DisplayName("小上下文模型：自动收紧输入预算与压缩阈值，避免溢出窗口")
    void smallContextModelClampsInputAndCompactionBudgets() {
        ModelCapabilityResolver.Capabilities small = new ModelCapabilityResolver.Capabilities(16_384, 4_096, "gateway");
        // 默认输入预算 32000 > 16384-4096-2048=10240，必须自动收紧
        assertThat(ModelCapabilityResolver.effectiveMaxInputTokens(32_000, small)).isEqualTo(10_240);
        // 压缩保留量不超过 45%（7372）
        int reserve = ModelCapabilityResolver.effectiveCompactionReserveTokens(32_000, small);
        assertThat(reserve).isLessThanOrEqualTo((int) (16_384 * 0.45));
        int keepRecent = ModelCapabilityResolver.effectiveCompactionKeepRecentTokens(20_000, reserve, small);
        assertThat(keepRecent).isLessThanOrEqualTo((16_384 - reserve) / 2);

        // 大上下文模型（1M / 64k）：压缩保留量自动提高到至少覆盖 maxTokens（65536），给思考链留足空间
        ModelCapabilityResolver.Capabilities large = new ModelCapabilityResolver.Capabilities(1_000_000, 65_536, "catalog");
        assertThat(ModelCapabilityResolver.effectiveMaxInputTokens(32_000, large)).isEqualTo(32_000);
        assertThat(ModelCapabilityResolver.effectiveCompactionReserveTokens(32_000, large)).isEqualTo(65_536);
    }

    @Test
    @DisplayName("模型名规范化与 URL 拼接口径")
    void normalizationAndUrlBuilding() {
        assertThat(ModelCapabilityResolver.normalizeModelId("deepseek-v4-pro-cc")).isEqualTo("deepseek-v4-pro");
        assertThat(ModelCapabilityResolver.normalizeModelId("ByteDance-deepseek-v4-pro")).isEqualTo("deepseek-v4-pro");
        assertThat(ModelCapabilityResolver.normalizeModelId("anthropic/claude-sonnet-4-20250514")).isEqualTo("claude-sonnet-4");
        assertThat(ModelCapabilityResolver.buildModelsUrl("http://1.2.3.4:8888/")).isEqualTo("http://1.2.3.4:8888/v1/models");
        assertThat(ModelCapabilityResolver.buildModelsUrl("http://1.2.3.4:8888/v1")).isEqualTo("http://1.2.3.4:8888/v1/models");
    }
}
