package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 模型上下文窗口（contextWindow）与最大输出上限（maxTokens）的 4 级自动探测解析器。
 *
 * <p>背景：pi 对自定义 provider 的 {@code models.json} 若未声明 {@code contextWindow}/{@code maxTokens}，
 * 会写死回退 {@code 128000 / 16384}；在不关闭模型深度思考（thinking）时，16384 输出上限容易被思考链耗尽而
 * {@code stop=length} 截断。本类按以下优先级自动解析并缓存结果：
 * <ol>
 *   <li>显式配置（{@code piagent.model.context-window} / {@code piagent.model.max-tokens}）；</li>
 *   <li>请求模型网关 {@code GET /v1/models} 读取窗口与输出元数据（适配 vLLM / LiteLLM / OpenRouter / NewAPI 等）；</li>
 *   <li>扫描 pi 内置模型目录（{@code @earendil-works/pi-ai/dist/providers/data/*.json}），按规范化模型名智能匹配
 *       （自动剥离网关常见前缀/后缀如 {@code -cc}、{@code ByteDance-}），并对 {@code maxTokens} 施加安全封顶；</li>
 *   <li>兜底基线（{@code 128000 / 32768}），保证思考模型有合理输出空间。</li>
 * </ol>
 */
@Slf4j
@Component
public class ModelCapabilityResolver {

    public static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    public static final int DEFAULT_MAX_TOKENS = 32_768;
    public static final int DEFAULT_MAX_TOKENS_CAP = 65_536;
    private static final int MIN_CONTEXT_WINDOW = 4_096;
    private static final int MIN_MAX_TOKENS = 1_024;

    private static final List<String> CONTEXT_WINDOW_KEYS = List.of(
            "context_window", "contextWindow", "context_length", "max_context_length",
            "max_model_len", "input_token_limit", "max_input_tokens"
    );
    private static final List<String> MAX_TOKENS_KEYS = List.of(
            "max_output_tokens", "maxOutputTokens", "max_tokens", "maxTokens",
            "max_completion_tokens", "output_token_limit"
    );
    private static final Pattern DATE_SUFFIX = Pattern.compile("-(20\\d{6}|20\\d{2}-\\d{2}-\\d{2})$");
    private static final List<String> KNOWN_ALIAS_SUFFIXES = List.of(
            "-cc", "-thinking", "-nothink", "-preview", "-latest", "-instruct", "-chat", "-turbo", "-fp8"
    );
    private static final List<String> KNOWN_VENDOR_PREFIXES = List.of(
            "bytedance-", "volc-", "volcengine-", "hw-", "huawei-", "aliyun-", "tencent-",
            "openai-", "anthropic-", "google-", "meta-", "deepseek-"
    );

    public record Capabilities(int contextWindow, int maxTokens, String source) {
    }

    private record CatalogEntry(String id, String normalizedId, int contextWindow, int maxTokens) {
    }

    private final int configuredContextWindow;
    private final int configuredMaxTokens;
    private final int maxTokensCap;
    private final int probeTimeoutMs;
    private final String apiKey;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, Capabilities> cache = new ConcurrentHashMap<>();

    public ModelCapabilityResolver() {
        this(0, 0, DEFAULT_MAX_TOKENS_CAP, 5_000, "");
    }

    @Autowired
    public ModelCapabilityResolver(
            @Value("${piagent.model.context-window:0}") int configuredContextWindow,
            @Value("${piagent.model.max-tokens:0}") int configuredMaxTokens,
            @Value("${piagent.model.max-tokens-cap:65536}") int maxTokensCap,
            @Value("${piagent.model.probe-timeout-ms:5000}") int probeTimeoutMs,
            @Value("${anthropic.api-key:}") String apiKey) {
        this.configuredContextWindow = configuredContextWindow;
        this.configuredMaxTokens = configuredMaxTokens;
        this.maxTokensCap = maxTokensCap > 0 ? maxTokensCap : DEFAULT_MAX_TOKENS_CAP;
        this.probeTimeoutMs = probeTimeoutMs > 0 ? probeTimeoutMs : 5_000;
        this.apiKey = apiKey == null ? "" : apiKey;
    }

    /** 解析并缓存指定网关 + 模型的能力上限；永不抛异常、不阻断启动。 */
    public Capabilities resolve(String baseUrl, String modelId, Path piInstallDir) {
        String key = (baseUrl == null ? "" : baseUrl.trim()) + "|"
                + (modelId == null ? "" : modelId.trim()) + "|"
                + (piInstallDir == null ? "" : piInstallDir.toAbsolutePath().normalize());
        return cache.computeIfAbsent(key, ignored -> resolveUncached(baseUrl, modelId, piInstallDir));
    }

    Capabilities resolveUncached(String baseUrl, String modelId, Path piInstallDir) {
        if (configuredContextWindow > 0 && configuredMaxTokens > 0) {
            Capabilities cap = sanitize(configuredContextWindow, configuredMaxTokens, "config");
            log.info("[PiAgent] 模型能力（显式配置）model={} -> contextWindow={}, maxTokens={}",
                    modelId, cap.contextWindow(), cap.maxTokens());
            return cap;
        }

        int ctx = configuredContextWindow;
        int out = configuredMaxTokens;
        List<String> sources = new ArrayList<>();
        if (ctx > 0 || out > 0) {
            sources.add("config");
        }

        // Tier 2: 探测模型网关 /v1/models
        if ((ctx <= 0 || out <= 0) && baseUrl != null && !baseUrl.isBlank() && modelId != null && !modelId.isBlank()) {
            Optional<Capabilities> probed = probeGateway(baseUrl, modelId);
            if (probed.isPresent()) {
                Capabilities g = probed.get();
                if (ctx <= 0 && g.contextWindow() > 0) {
                    ctx = g.contextWindow();
                }
                if (out <= 0 && g.maxTokens() > 0) {
                    out = Math.min(g.maxTokens(), maxTokensCap);
                }
                sources.add(g.source());
            }
        }

        // Tier 3: 扫描 pi 本地模型目录匹配
        if ((ctx <= 0 || out <= 0) && piInstallDir != null && modelId != null && !modelId.isBlank()) {
            Optional<Capabilities> catalog = lookupPiCatalog(piInstallDir, modelId);
            if (catalog.isPresent()) {
                Capabilities c = catalog.get();
                if (ctx <= 0 && c.contextWindow() > 0) {
                    ctx = c.contextWindow();
                }
                if (out <= 0 && c.maxTokens() > 0) {
                    out = Math.min(c.maxTokens(), maxTokensCap);
                }
                sources.add(c.source());
            }
        }

        // Tier 4: 兜底基线
        if (ctx <= 0) {
            ctx = DEFAULT_CONTEXT_WINDOW;
            sources.add("fallback-ctx");
        }
        if (out <= 0) {
            out = DEFAULT_MAX_TOKENS;
            sources.add("fallback-out");
        }

        Capabilities finalCap = sanitize(ctx, out, String.join("+", sources));
        log.info("[PiAgent] 模型能力探测 model={} -> contextWindow={}, maxTokens={} (source={})",
                modelId, finalCap.contextWindow(), finalCap.maxTokens(), finalCap.source());
        return finalCap;
    }

    /** 保证参数处于合法且自洽的范围（输出上限不超过上下文窗口一半）。 */
    static Capabilities sanitize(int contextWindow, int maxTokens, String source) {
        int safeCtx = Math.max(MIN_CONTEXT_WINDOW, contextWindow);
        int safeOut = Math.max(MIN_MAX_TOKENS, Math.min(maxTokens, safeCtx / 2));
        return new Capabilities(safeCtx, safeOut, source);
    }

    /**
     * 按探测到的模型窗口计算安全的提交前输入预算：
     * 绝不超过「模型窗口 − 最大输出 − 2048」，小窗模型自动收紧，大窗模型沿用配置的成本上限。
     */
    public static int effectiveMaxInputTokens(int configuredMaxInputTokens, Capabilities cap) {
        int base = configuredMaxInputTokens > 0 ? configuredMaxInputTokens : 32_000;
        if (cap == null) {
            return base;
        }
        int safeHeadroom = Math.max(2_048, cap.contextWindow() - cap.maxTokens() - 2_048);
        return Math.min(base, safeHeadroom);
    }

    /**
     * 计算 pi 会话自动压缩的 reserveTokens：为深度思考与正文输出留足空间，
     * 同时不超过上下文窗口的 45%（避免小窗模型每轮都强制压缩）。
     */
    public static int effectiveCompactionReserveTokens(int configuredReserveTokens, Capabilities cap) {
        int base = configuredReserveTokens > 0 ? configuredReserveTokens : 32_000;
        if (cap == null) {
            return base;
        }
        int desired = Math.max(base, cap.maxTokens());
        int ceiling = Math.max(2_048, (int) (cap.contextWindow() * 0.45));
        return Math.min(desired, ceiling);
    }

    /** 计算 pi 会话压缩的 keepRecentTokens：不超过窗口扣除 reserve 后的一半。 */
    public static int effectiveCompactionKeepRecentTokens(int configuredKeepRecentTokens,
                                                          int effectiveReserveTokens,
                                                          Capabilities cap) {
        int base = configuredKeepRecentTokens > 0 ? configuredKeepRecentTokens : 20_000;
        if (cap == null) {
            return base;
        }
        int remaining = Math.max(2_048, cap.contextWindow() - effectiveReserveTokens);
        return Math.min(base, Math.max(2_048, remaining / 2));
    }

    /** Tier 2：调用网关 /v1/models（支持单测覆写 fetchModelsJson）。 */
    Optional<Capabilities> probeGateway(String baseUrl, String modelId) {
        try {
            String url = buildModelsUrl(baseUrl);
            String body = fetchModelsJson(url);
            if (body == null || body.isBlank()) {
                return Optional.empty();
            }
            return parseGatewayModelsJson(body, modelId);
        } catch (Exception e) {
            log.debug("[PiAgent] 探测网关 /v1/models 失败（将回退本地目录）: {}", e.getMessage());
            return Optional.empty();
        }
    }

    static String buildModelsUrl(String baseUrl) {
        String trimmed = baseUrl.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/models";
        }
        return trimmed + "/v1/models";
    }

    String fetchModelsJson(String url) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(probeTimeoutMs))
                .build();
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(probeTimeoutMs))
                .GET()
                .header("Accept", "application/json")
                .header("anthropic-version", "2023-06-01");
        if (!apiKey.isBlank()) {
            req.header("Authorization", "Bearer " + apiKey);
            req.header("x-api-key", apiKey);
        }
        HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            log.debug("[PiAgent] GET {} 返回 HTTP {}", url, resp.statusCode());
            return null;
        }
        return resp.body();
    }

    Optional<Capabilities> parseGatewayModelsJson(String json, String modelId) {
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode list = root.has("data") && root.get("data").isArray() ? root.get("data")
                    : (root.has("models") && root.get("models").isArray() ? root.get("models") : null);
            if (list == null) {
                return Optional.empty();
            }
            JsonNode exact = null;
            JsonNode ciMatch = null;
            for (JsonNode item : list) {
                String id = textField(item, "id", "name");
                if (id == null) {
                    continue;
                }
                if (id.equals(modelId)) {
                    exact = item;
                    break;
                }
                if (ciMatch == null && id.equalsIgnoreCase(modelId)) {
                    ciMatch = item;
                }
            }
            JsonNode target = exact != null ? exact : ciMatch;
            if (target == null) {
                return Optional.empty();
            }
            int ctx = firstPositiveInt(target, CONTEXT_WINDOW_KEYS);
            int out = firstPositiveInt(target, MAX_TOKENS_KEYS);
            if (ctx <= 0 && out <= 0) {
                return Optional.empty();
            }
            return Optional.of(new Capabilities(ctx, out, "gateway:/v1/models"));
        } catch (Exception e) {
            log.debug("[PiAgent] 解析 /v1/models 响应失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Tier 3：在 pi 本地 providers/data/*.json 目录里按精确/规范化模型名匹配能力。 */
    Optional<Capabilities> lookupPiCatalog(Path piInstallDir, String modelId) {
        Path dataDir = piInstallDir.resolve("node_modules")
                .resolve("@earendil-works").resolve("pi-ai")
                .resolve("dist").resolve("providers").resolve("data");
        return lookupCatalogDir(dataDir, modelId);
    }

    Optional<Capabilities> lookupCatalogDir(Path dataDir, String modelId) {
        if (dataDir == null || !Files.isDirectory(dataDir)) {
            return Optional.empty();
        }
        List<CatalogEntry> entries = loadCatalogEntries(dataDir);
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        return matchCatalog(entries, modelId);
    }

    private List<CatalogEntry> loadCatalogEntries(Path dataDir) {
        Map<String, CatalogEntry> bestById = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(dataDir)) {
            List<Path> jsonFiles = files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
            for (Path file : jsonFiles) {
                try {
                    JsonNode root = objectMapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
                    collectCatalogNodes(root, bestById);
                } catch (Exception ignored) {
                    // 单个坏目录文件不影响其它目录
                }
            }
        } catch (Exception e) {
            log.debug("[PiAgent] 扫描 pi 模型目录失败: {}", e.getMessage());
        }
        return List.copyOf(bestById.values());
    }

    private void collectCatalogNodes(JsonNode node, Map<String, CatalogEntry> bestById) {
        if (node == null || !node.isObject()) {
            return;
        }
        if (node.has("id") && node.get("id").isTextual()
                && (node.has("contextWindow") || node.has("maxTokens"))) {
            String id = node.get("id").asText();
            int ctx = node.path("contextWindow").asInt(0);
            int out = node.path("maxTokens").asInt(0);
            if (ctx > 0 || out > 0) {
                String key = id.toLowerCase(Locale.ROOT);
                CatalogEntry existing = bestById.get(key);
                if (existing == null || ctx > existing.contextWindow()) {
                    bestById.put(key, new CatalogEntry(id, normalizeModelId(id), ctx, out));
                }
            }
            return;
        }
        node.fields().forEachRemaining(entry -> collectCatalogNodes(entry.getValue(), bestById));
    }

    private Optional<Capabilities> matchCatalog(List<CatalogEntry> entries, String modelId) {
        String rawLower = modelId.trim().toLowerCase(Locale.ROOT);
        String strippedSlash = rawLower.contains("/") ? rawLower.substring(rawLower.lastIndexOf('/') + 1) : rawLower;
        String normalized = normalizeModelId(modelId);

        // 1. 精确 id 匹配（含去 provider/ 后）
        for (CatalogEntry e : entries) {
            String eid = e.id().toLowerCase(Locale.ROOT);
            if (eid.equals(rawLower) || eid.equals(strippedSlash)) {
                return Optional.of(new Capabilities(e.contextWindow(), e.maxTokens(), "pi-catalog:" + e.id()));
            }
        }
        // 2. 规范化模型名精确匹配（如 deepseek-v4-pro-cc / ByteDance-deepseek-v4-pro -> deepseek-v4-pro）
        for (CatalogEntry e : entries) {
            if (!normalized.isEmpty() && (e.normalizedId().equals(normalized) || e.id().toLowerCase(Locale.ROOT).equals(normalized))) {
                return Optional.of(new Capabilities(e.contextWindow(), e.maxTokens(), "pi-catalog:" + e.id()));
            }
        }
        // 3. 最长边界前缀匹配（防止短名字误匹配，要求前缀长度 >= 6 且落在 '-' 边界上）
        return entries.stream()
                .filter(e -> e.normalizedId().length() >= 6 && (
                        normalized.startsWith(e.normalizedId() + "-")
                                || e.normalizedId().startsWith(normalized + "-")))
                .max(Comparator.comparingInt(e -> e.normalizedId().length()))
                .map(e -> new Capabilities(e.contextWindow(), e.maxTokens(), "pi-catalog:" + e.id()));
    }

    /** 规范化模型名：小写、去 provider/ 前缀、去常见厂商别名与网关后缀。 */
    static String normalizeModelId(String modelId) {
        if (modelId == null) {
            return "";
        }
        String s = modelId.trim().toLowerCase(Locale.ROOT);
        int slash = s.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < s.length()) {
            s = s.substring(slash + 1);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            String withoutDate = DATE_SUFFIX.matcher(s).replaceFirst("");
            if (!withoutDate.equals(s)) {
                s = withoutDate;
                changed = true;
            }
            for (String suffix : KNOWN_ALIAS_SUFFIXES) {
                if (s.endsWith(suffix) && s.length() > suffix.length() + 3) {
                    s = s.substring(0, s.length() - suffix.length());
                    changed = true;
                }
            }
        }
        for (String prefix : KNOWN_VENDOR_PREFIXES) {
            // 仅当前缀后面还有完整模型家族名时才剥（例如 ByteDance-deepseek-v4-pro -> deepseek-v4-pro，
            // 不把 deepseek-v4-pro 剥成 v4-pro）
            if (s.startsWith(prefix) && !prefix.equals("deepseek-") && s.length() > prefix.length() + 4) {
                s = s.substring(prefix.length());
                break;
            }
        }
        return s;
    }

    private static String textField(JsonNode node, String... keys) {
        for (String k : keys) {
            JsonNode v = node.get(k);
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                return v.asText();
            }
        }
        return null;
    }

    private static int firstPositiveInt(JsonNode node, List<String> keys) {
        for (String k : keys) {
            JsonNode v = node.get(k);
            if (v != null && v.isNumber() && v.asInt(0) > 0) {
                return v.asInt();
            }
        }
        // 有些网关把窗口字段嵌在 limits / metadata 子对象里
        for (String nested : List.of("limits", "metadata", "architecture", "top_provider")) {
            JsonNode sub = node.get(nested);
            if (sub != null && sub.isObject()) {
                for (String k : keys) {
                    JsonNode v = sub.get(k);
                    if (v != null && v.isNumber() && v.asInt(0) > 0) {
                        return v.asInt();
                    }
                }
            }
        }
        return 0;
    }
}
