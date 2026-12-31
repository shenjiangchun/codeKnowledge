package com.huawei.hisi.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.piagent.PiAgentProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动时打印「当前生效」的模型配置并做一次模型目录软校验（2026-12-31 内网缺陷 D1/D7 加固）。
 *
 * <p>背景：内网多次出现「改了 config/application-local.yml 不生效」——因为设置页/手工写的
 * {@code ~/.hisi-devtool/application.yml} 被 {@code DevToolApplication} 挂成 additional-location，优先级更高；
 * 以及模型名在网关侧不存在（GLM-4.7-Flash 返回 503 model_not_found）却静默重试。这里做两件事：
 * <ul>
 *   <li>把生效的 baseUrl / model / 「apiKey 是否已配置」（不打印密钥）打进启动日志，并提示双配置源风险；</li>
 *   <li>异步、带短超时地对 text-model / embedding 的 {@code /models} 做软校验：模型不在网关列表里打 ERROR
 *       并列出可用模型；网关不支持 /models 或临时不可达只打 WARN，<b>不阻塞启动</b>。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelConfigStartupCheck implements ApplicationRunner {

    private final TextModelConfig textModel;
    private final EmbeddingModelConfig embedding;
    private final PiAgentProperties piAgent;
    private final ObjectMapper objectMapper;

    @Value("${anthropic.base-url:}")
    private String anthropicBaseUrl;
    @Value("${anthropic.api-key:}")
    private String anthropicApiKey;
    @Value("${anthropic.model:}")
    private String anthropicModel;
    @Value("${hisi.model-catalog-check.enabled:true}")
    private boolean catalogCheckEnabled;
    @Value("${hisi.model-catalog-check.timeout-ms:3000}")
    private long timeoutMs;

    @Override
    public void run(ApplicationArguments args) {
        logEffectiveConfig();
        if (!catalogCheckEnabled || isTestRuntime()) {
            return;
        }
        Thread checker = new Thread(this::checkCatalog, "model-catalog-check");
        checker.setDaemon(true);
        checker.start();
    }

    /** 生效配置（密钥只打「已配置/空」）。 */
    private void logEffectiveConfig() {
        log.info("[ModelConfig] 生效配置 text-model: baseUrl={} model={} apiKey={}",
                safe(textModel.getBaseUrl()), safe(textModel.getModel()), keyState(textModel.getApiKey()));
        log.info("[ModelConfig] 生效配置 embedding: baseUrl={} model={} dimension={} apiKey={}",
                safe(embedding.getBaseUrl()), safe(embedding.getModel()), embedding.getDimension(),
                keyState(embedding.getApiKey()));
        log.info("[ModelConfig] 生效配置 anthropic: baseUrl={} model={} apiKey={}",
                safe(anthropicBaseUrl), safe(anthropicModel), keyState(anthropicApiKey));
        log.info("[ModelConfig] 生效配置 piagent: modelBaseUrl={} modelId={} fallbackModels={}",
                safe(piAgent.getModelBaseUrl()), safe(piAgent.getModelId()),
                piAgent.getFallback() == null ? List.of() : piAgent.getFallback().getModels());

        if (isBlank(textModel.getApiKey())) {
            log.warn("[ModelConfig] text-model.api-key 为空：语义/方法描述生成会 401/503。"
                    + "请检查 config/application-local.yml 是否被更高优先级的 ~/.hisi-devtool/application.yml 覆盖，"
                    + "或设置环境变量 TEXT_MODEL_API_KEY");
        }
        if (isBlank(embedding.getApiKey())) {
            log.warn("[ModelConfig] embedding.api-key 为空：向量生成会失败（EMBEDDING_API_KEY / application-local.yml）");
        }
        if (isBlank(anthropicApiKey) || isBlank(anthropicBaseUrl)) {
            log.warn("[ModelConfig] anthropic.* 未配置完整（baseUrl/apiKey）：结构化聚合（DeepseekJsonClient）"
                    + "与 pi 模型代理（/api/llm-proxy，团队链/架构分析）会 401/失败；"
                    + "请配置 config/application-local.yml 的 anthropic 段或环境变量 ANTHROPIC_URL/ANTHROPIC_API_KEY/ANTHROPIC_MODEL");
        }
        if (isBlank(piAgent.getModelId())) {
            log.warn("[ModelConfig] piagent.model-id 为空：pi 流（修复链/架构分析）会使用空模型名");
        }
        // 双配置源提示（D1）：~/.hisi-devtool/application.yml 由 DevToolApplication 挂载，优先级高于 config/application-local.yml
        try {
            Path userConfig = Paths.get(System.getProperty("user.home", ""), ".hisi-devtool", "application.yml");
            if (Files.isRegularFile(userConfig)) {
                log.warn("[ModelConfig] 检测到 {}（由设置页/手工写入）：它优先级高于 config/application-local.yml，"
                        + "若改了 application-local.yml 不生效请检查该文件里的 text-model/embedding/anthropic 段", userConfig);
            }
        } catch (Exception ignored) {
            // 只是提示，不影响启动
        }
    }

    /** 异步软校验：text-model / embedding 配置的模型是否在网关 /models 列表里。 */
    private void checkCatalog() {
        checkOne("text-model", textModel.getBaseUrl(), textModel.getApiKey(), textModel.getModel());
        checkOne("embedding", embedding.getBaseUrl(), embedding.getApiKey(), embedding.getModel());
    }

    private void checkOne(String channel, String baseUrl, String apiKey, String model) {
        if (isBlank(baseUrl) || isBlank(apiKey) || isBlank(model)) {
            return;
        }
        String url = stripTrailingSlash(baseUrl.trim()) + "/models";
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(Math.max(500, timeoutMs)))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(Math.max(500, timeoutMs)))
                    .header("Authorization", "Bearer " + apiKey)
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("[ModelCatalog] {} 无法校验模型（/models 返回 HTTP {}），跳过：{}/{}",
                        channel, response.statusCode(), url, model);
                return;
            }
            List<String> available = parseModelIds(response.body());
            if (available.isEmpty()) {
                log.warn("[ModelCatalog] {} /models 未返回可识别的模型列表，跳过校验：{}", channel, url);
                return;
            }
            if (!available.contains(model)) {
                log.error("[ModelCatalog] {} 配置的模型在网关不存在：model={} baseUrl={}，网关可用模型={}。"
                                + "（常见原因：模型名写错，或被 ~/.hisi-devtool/application.yml 的旧值覆盖）",
                        channel, model, baseUrl, available);
            } else {
                log.info("[ModelCatalog] {} 模型校验通过：model={}（网关共 {} 个可用模型）",
                        channel, model, available.size());
            }
        } catch (Exception e) {
            log.warn("[ModelCatalog] {} 模型目录软校验跳过（{}）：{} / {}", channel,
                    e.getClass().getSimpleName(), url, e.getMessage());
        }
    }

    /** 解析 OpenAI 兼容的 /models 响应：data[].id（或 models[].id / 字符串数组）。 */
    private List<String> parseModelIds(String body) {
        List<String> ids = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode arr = root.isArray() ? root : (root.has("data") ? root.get("data") : root.get("models"));
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    if (item.isTextual()) {
                        ids.add(item.asText());
                    } else if (item.has("id")) {
                        ids.add(item.get("id").asText());
                    } else if (item.has("model")) {
                        ids.add(item.get("model").asText());
                    }
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 或结构不同：返回空列表，调用方按「无法校验」处理
        }
        return ids;
    }

    /** 在 junit 存在的类路径（单测/切片测试）下不发起真实网络请求。 */
    static boolean isTestRuntime() {
        return Thread.currentThread().getContextClassLoader() != null
                && Thread.currentThread().getContextClassLoader()
                .getResource("org/junit/platform/launcher/Launcher.class") != null;
    }

    private static String keyState(String apiKey) {
        return isBlank(apiKey) ? "空" : "已配置";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
