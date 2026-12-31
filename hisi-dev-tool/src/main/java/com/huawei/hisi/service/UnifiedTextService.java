package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.huawei.hisi.config.ProxyConfig;
import com.huawei.hisi.config.TextModelConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 统一自然语言生成服务
 * 调用 OpenAI 兼容的 /chat/completions 端点，配置来自 TextModelConfig。
 *
 * <p>并发控制：进程内 LLM 网关（{@code llmgateway}）统一限流 +
 * 429 / Retry-After / 偶发 IO 异常的指数退避重试。
 *
 * 取代原来 ZhipuService 的 generateText / generateDescription 功能。
 */
@Slf4j
@Service
public class UnifiedTextService {

    private final TextModelConfig config;
    private final ProxyConfig proxyConfig;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.huawei.hisi.llmgateway.LlmGateway gateway;

    /** 批量描述 JSON 解析失败累计（进程内埋点，随告警日志输出，观察模型格式能力的漂移）。 */
    private static final AtomicLong JSON_PARSE_FAILS = new AtomicLong();

    public UnifiedTextService(TextModelConfig config, ProxyConfig proxyConfig,
                              com.huawei.hisi.llmgateway.LlmGateway gateway) {
        this.config = config;
        this.proxyConfig = proxyConfig;
        this.gateway = gateway;
    }

    /**
     * 生成代码描述
     */
    public String generateDescription(String className, String methodName, String signature, String comment) {
        String prompt = buildCodeDescriptionPrompt(className, methodName, signature, comment);
        return generateText(prompt);
    }

    /**
     * 基于方法体内容生成详细描述
     */
    public String generateDescriptionWithBody(String className, String methodName, String signature, String methodBody) {
        String truncatedBody = methodBody != null && methodBody.length() > 2000
                ? methodBody.substring(0, 2000) + "\n// ... (truncated)"
                : methodBody;

        String prompt = String.format("""
                你是专业的Java代码语义解析专家，请用简洁精准的中文描述下面Java方法的核心功能、业务意图，不超过80字，不要输出代码。

                类名：%s
                方法名：%s
                签名：%s
                方法体：
                %s

                请直接输出描述，不要有任何额外内容。
                """, className, methodName, signature, truncatedBody != null ? truncatedBody : "无");
        return generateText(prompt);
    }

    /**
     * 通用文本生成。
     *
     * <p>推理模型（GLM-4.7-flashX / DeepSeek-R1 / Qwen3 等）会在
     * {@code reasoning_content} 中输出思考链，再在 {@code content} 输出答案。
     * 若 {@code finish_reason=length}（token 预算耗尽），会自动以 2x max_tokens 重试一次。
     */
    public String generateText(String prompt) {
        return generateText(prompt, 100);
    }

    /**
     * 通用文本生成，结果截断上限可配置。
     * 入口详细描述（100-200 字目标）需用 {@link #generateTextWithLimit} 避免被 100 字截断。
     */
    public String generateTextWithLimit(String prompt, int maxChars) {
        return generateText(prompt, maxChars);
    }

    private String generateText(String prompt, int maxChars) {
        int maxRetries = config.getMaxRetries();
        long baseDelay = config.getRetryBaseDelayMs();

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                // 阶段1：构建请求 & 调用 API（准入由进程内网关统一控制）
                long apiStart = System.currentTimeMillis();
                String url = config.getBaseUrl() + "/chat/completions";

                ObjectNode requestBody = objectMapper.createObjectNode();
                requestBody.put("model", config.getModel());
                requestBody.put("temperature", config.getTemperature());
                requestBody.put("max_tokens", config.getMaxTokens());

                // 关闭推理模型的思考模式，避免 reasoning_content 消耗 token 预算
                // GLM-4.5+: thinking: {"type": "disabled"}
                // Qwen3+: chat_template_kwargs: {"enable_thinking": false}
                disableThinking(requestBody, config.getModel());

                ArrayNode messages = requestBody.putArray("messages");
                ObjectNode userMessage = messages.addObject();
                userMessage.put("role", "user");
                userMessage.put("content", prompt);

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + config.getApiKey());

                HttpEntity<String> entity = new HttpEntity<>(
                        objectMapper.writeValueAsString(requestBody), headers);

                String requestJson = objectMapper.writeValueAsString(requestBody);
                log.info("[TextModel] 开始调用API: url={}, model={}, max_tokens={}, attempt={}/{}",
                        url, config.getModel(), config.getMaxTokens(), attempt + 1, maxRetries + 1);
                log.info("[TextModel] 请求体: {}", truncate(requestJson, 500));

                RestTemplate rt = proxyConfig.getCurrentRestTemplate();
                ResponseEntity<String> response = gateway.call(
                        com.huawei.hisi.llmgateway.LlmRequest.of("glm-text", "generate_text", config.getModel()),
                        () -> rt.exchange(url, HttpMethod.POST, entity, String.class));
                long apiMs = System.currentTimeMillis() - apiStart;
                log.info("[TextModel] API响应耗时={}ms, status={}, body={}", apiMs, response.getStatusCode(), truncate(response.getBody(), 300));

                String result = extractTextContent(response.getBody(), maxChars);

                // finish_reason=length → token 预算不够，推理模型思考链吃光了预算
                // 用 2x max_tokens 重试一次（不走外层重试循环，因为不是错误，只是截断）
                if (isFinishReasonLength(response.getBody()) && config.getMaxTokens() < 2048) {
                    log.warn("[TextModel] finish_reason=length, 以 max_tokens={} 重试一次", config.getMaxTokens() * 2);
                    String longer = retryWithMoreTokens(prompt, config.getMaxTokens() * 2, maxChars);
                    // 重试可能超时返回 null——保留首轮已经拿到的有效结果，而不是覆盖成 null
                    if (longer != null) {
                        result = longer;
                    }
                }

                return result;

            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && attempt < maxRetries) {
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[TextModel] 限流(429)，第{}次重试，等待{}ms (Retry-After 优先)", attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                log.error("[TextModel] 文本生成失败: status={}, body={}",
                        e.getStatusCode(), truncate(e.getResponseBodyAsString(), 200));
                throw new RuntimeException("文本生成失败: " + e.getMessage(), e);
            } catch (HttpServerErrorException e) {
                log.error("[TextModel] 服务端错误: status={}, body={}",
                        e.getStatusCode(), truncate(e.getResponseBodyAsString(), 500));
                failFastIfPermanentServerError("文本生成", e);
                if (attempt < maxRetries) {
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[TextModel] 服务端错误({})，第{}次重试，等待{}ms",
                            e.getStatusCode().value(), attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                log.error("[TextModel] 文本生成失败(5xx 重试耗尽): {}", e.getMessage());
                throw new RuntimeException("文本生成失败: " + e.getMessage(), e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    long delay = baseDelay * (1L << attempt);
                    log.warn("[TextModel] IO 异常({})，第{}次重试，等待{}ms",
                            e.getMostSpecificCause().getClass().getSimpleName(), attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                log.error("[TextModel] 文本生成失败(IO 重试耗尽): {}", e.getMessage());
                throw new RuntimeException("文本生成失败: " + e.getMessage(), e);
            } catch (Exception e) {
                log.error("[TextModel] 文本生成失败: {}", e.getMessage());
                throw new RuntimeException("文本生成失败: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("文本生成失败: 超过最大重试次数 (" + maxRetries + ")");
    }

    /**
     * 检测响应中 finish_reason 是否为 length（token 预算耗尽被截断）。
     */
    private boolean isFinishReasonLength(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.get("choices");
            if (choices != null && choices.isArray() && !choices.isEmpty()) {
                String fr = choices.get(0).has("finish_reason")
                        ? choices.get(0).get("finish_reason").asText() : "";
                return "length".equals(fr);
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * 2026-12-31 内网缺陷 D2：网关把「模型不存在 / 渠道未配置 / 密钥无效 / 额度耗尽」这类永久性错误
     * 以 HTTP 503 返回（如 model_not_found），过去会被当成临时 5xx 无脑重试满 4 轮。
     * 命中这些标记就不再重试，直接把配置问题暴露出来。
     */
    static final List<String> PERMANENT_SERVER_ERROR_MARKERS = List.of(
            "model_not_found",
            "model_not_exist",
            "No available channel for model",
            "invalid_api_key",
            "insufficient_quota"
    );

    /** 响应体是否是永久性错误（重试无意义）。 */
    static boolean isPermanentServerError(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        for (String marker : PERMANENT_SERVER_ERROR_MARKERS) {
            if (body.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 取 5xx 响应体并检查是否永久性错误；是则抛带配置提示的异常（让调用方与日志一眼看到根因）。 */
    private void failFastIfPermanentServerError(String scene, HttpServerErrorException e) {
        String body = truncate(e.getResponseBodyAsString(), 500);
        if (!isPermanentServerError(body)) {
            return;
        }
        log.error("[TextModel] {} 配置/模型错误（不重试）: status={}, body={}", scene, e.getStatusCode(), body);
        throw new RuntimeException(scene + "失败（配置错误，不重试）: model=" + config.getModel()
                + " status=" + e.getStatusCode().value() + " body=" + body, e);
    }

    /**
     * 以更大的 max_tokens 重试一次文本生成（用于推理模型思考链消耗预算的场景）。
     */
    private String retryWithMoreTokens(String prompt, int overrideMaxTokens, int maxChars) {
        try {
            String url = config.getBaseUrl() + "/chat/completions";

            ObjectNode requestBody = objectMapper.createObjectNode();
            requestBody.put("model", config.getModel());
            requestBody.put("temperature", config.getTemperature());
            requestBody.put("max_tokens", overrideMaxTokens);

            // 关闭推理模型的思考模式
            disableThinking(requestBody, config.getModel());

            ArrayNode messages = requestBody.putArray("messages");
            ObjectNode userMessage = messages.addObject();
            userMessage.put("role", "user");
            userMessage.put("content", prompt);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Authorization", "Bearer " + config.getApiKey());

            HttpEntity<String> entity = new HttpEntity<>(
                    objectMapper.writeValueAsString(requestBody), headers);

            log.info("[TextModel] 以 max_tokens={} 重试文本生成", overrideMaxTokens);

            RestTemplate rt = proxyConfig.getCurrentRestTemplate();
            ResponseEntity<String> response = gateway.call(
                    com.huawei.hisi.llmgateway.LlmRequest.of("glm-text", "retry_more_tokens", config.getModel()),
                    () -> rt.exchange(url, HttpMethod.POST, entity, String.class));
            log.info("[TextModel] 重试文本生成成功: status={}, body={}", response.getStatusCode(), truncate(response.getBody(), 300));

            return extractTextContent(response.getBody(), maxChars);
        } catch (Exception e) {
            log.warn("[TextModel] 重试文本生成失败: {}, 使用上一次的结果", e.getMessage());
            return null;
        }
    }

    /**
     * 通用 Chat 调用 — 支持独立的 system / user prompt，返回完整响应文本（不截断）。
     *
     * <p>适用于需要自定义 system prompt 且返回内容较长的场景（如查询分解），
     * 区别于 {@link #generateText(String)} 的 100 字截断和单 prompt 设计。
     *
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户输入
     * @param maxTokens    本次调用最大 token 数（覆盖默认配置）
     * @return 完整的响应文本
     */
    public String chat(String systemPrompt, String userPrompt, int maxTokens) {
        int maxRetries = config.getMaxRetries();
        long baseDelay = config.getRetryBaseDelayMs();

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                String url = config.getBaseUrl() + "/chat/completions";

                ObjectNode requestBody = objectMapper.createObjectNode();
                requestBody.put("model", config.getModel());
                requestBody.put("temperature", config.getTemperature());
                requestBody.put("max_tokens", maxTokens);

                // 关闭推理模型的思考模式
                disableThinking(requestBody, config.getModel());

                ArrayNode messages = requestBody.putArray("messages");
                ObjectNode sysMsg = messages.addObject();
                sysMsg.put("role", "system");
                sysMsg.put("content", systemPrompt);
                ObjectNode userMsg = messages.addObject();
                userMsg.put("role", "user");
                userMsg.put("content", userPrompt);

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + config.getApiKey());

                HttpEntity<String> entity = new HttpEntity<>(
                        objectMapper.writeValueAsString(requestBody), headers);

                log.info("[TextModel] chat: model={}, max_tokens={}, attempt={}/{}",
                        config.getModel(), maxTokens, attempt + 1, maxRetries + 1);

                RestTemplate rt = proxyConfig.getCurrentRestTemplate();
                ResponseEntity<String> response = gateway.call(
                        com.huawei.hisi.llmgateway.LlmRequest.of("glm-text", "chat", config.getModel()),
                        () -> rt.exchange(url, HttpMethod.POST, entity, String.class));

                return extractFullTextContent(response.getBody());

            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && attempt < maxRetries) {
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[TextModel] chat: 限流(429)，第{}次重试，等待{}ms", attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                throw new RuntimeException("chat 调用失败: " + e.getMessage(), e);
            } catch (HttpServerErrorException e) {
                failFastIfPermanentServerError("chat 调用", e);
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("chat 调用失败: " + e.getMessage(), e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("chat 调用失败(IO): " + e.getMessage(), e);
            } catch (Exception e) {
                throw new RuntimeException("chat 调用失败: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("chat 调用失败: 超过最大重试次数");
    }

    /**
     * 结构化 JSON Chat 调用（json_object 强制），返回完整响应文本（不截断）。
     * 供入口合并单调用 {brief, detailed} 等结构化输出场景使用。
     */
    public String chatJson(String systemPrompt, String userPrompt, int maxTokens) {
        int maxRetries = config.getMaxRetries();
        long baseDelay = config.getBatchRetryBaseDelayMs();

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                String url = config.getBaseUrl() + "/chat/completions";

                ObjectNode requestBody = objectMapper.createObjectNode();
                requestBody.put("model", config.getModel());
                requestBody.put("temperature", 0.0);
                requestBody.put("max_tokens", maxTokens);

                disableThinking(requestBody, config.getModel());
                ObjectNode rf = requestBody.putObject("response_format");
                rf.put("type", "json_object");

                ArrayNode messages = requestBody.putArray("messages");
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    ObjectNode sysMsg = messages.addObject();
                    sysMsg.put("role", "system");
                    sysMsg.put("content", systemPrompt);
                }
                ObjectNode userMsg = messages.addObject();
                userMsg.put("role", "user");
                userMsg.put("content", userPrompt);

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + config.getApiKey());

                HttpEntity<String> entity = new HttpEntity<>(
                        objectMapper.writeValueAsString(requestBody), headers);

                RestTemplate rt = proxyConfig.getCurrentRestTemplate();
                ResponseEntity<String> response = gateway.call(
                        com.huawei.hisi.llmgateway.LlmRequest.batch("glm-text", "chat_json", config.getModel()),
                        () -> rt.exchange(url, HttpMethod.POST, entity, String.class));

                return extractFullTextContent(response.getBody());

            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && attempt < maxRetries) {
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[TextModel] chatJson: 限流(429)，第{}次重试，等待{}ms", attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                throw new RuntimeException("chatJson 调用失败: " + e.getMessage(), e);
            } catch (HttpServerErrorException e) {
                failFastIfPermanentServerError("chatJson 调用", e);
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("chatJson 调用失败: " + e.getMessage(), e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("chatJson 调用失败(IO): " + e.getMessage(), e);
            } catch (Exception e) {
                throw new RuntimeException("chatJson 调用失败: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("chatJson 调用失败: 超过最大重试次数");
    }

    /**
     * 从 chat/completions 响应提取完整文本内容（不截断）。
     * 供 {@link #chat} 使用，区别于 {@link #extractTextContent} 的 100 字截断。
     */
    private String extractFullTextContent(String response) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new RuntimeException("chat: 无法从响应提取内容");
            }
            JsonNode message = choices.get(0).get("message");
            if (message == null) {
                throw new RuntimeException("chat: 响应中无 message 字段");
            }
            String content = message.has("content") ? message.get("content").asText().trim() : "";
            // 兜底: 推理模型思考链消耗预算时取 reasoning_content
            if (content.isEmpty() && message.has("reasoning_content")) {
                String reasoning = message.get("reasoning_content").asText("").trim();
                if (!reasoning.isEmpty()) {
                    int lastNl = reasoning.lastIndexOf('\n');
                    content = (lastNl >= 0 && lastNl < reasoning.length() - 1)
                            ? reasoning.substring(lastNl + 1).trim()
                            : reasoning;
                }
            }
            return content;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("chat: 解析响应失败: " + e.getMessage(), e);
        }
    }

    /**
     * 检查服务是否可用
     */
    public boolean isAvailable() {
        return config.getApiKey() != null && !config.getApiKey().isBlank();
    }


    /**
     * 多模态文本生成 — 支持图片输入
     *
     * <p>图片格式遵循 OpenAI Vision API：
     * {@code [{"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,..."}]}}
     *
     * @param textPrompt 文本提示词（不能为空）
     * @param images     图片内容数组（OpenAI vision 格式）
     * @param maxTokens  最大 token 数
     * @return 生成的文本内容（不截断）
     */
    public String generateWithImages(String textPrompt, java.util.List<java.util.Map<String, Object>> images, int maxTokens) {
        // 参数校验
        if (textPrompt == null || textPrompt.isBlank()) {
            throw new IllegalArgumentException("textPrompt is required");
        }
        if (images == null || images.isEmpty()) {
            return chat("", textPrompt, maxTokens);
        }

        int maxRetries = config.getMaxRetries();
        long baseDelay = config.getRetryBaseDelayMs();

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                String url = config.getBaseUrl() + "/chat/completions";

                ObjectNode requestBody = objectMapper.createObjectNode();
                requestBody.put("model", config.getVisionModel() != null ? config.getVisionModel() : config.getModel());
                requestBody.put("temperature", config.getTemperature());
                requestBody.put("max_tokens", maxTokens);

                ArrayNode messages = requestBody.putArray("messages");
                ObjectNode userMsg = messages.addObject();
                userMsg.put("role", "user");

                // 构建多模态 content 数组：文本 + 图片
                ArrayNode contentArray = userMsg.putArray("content");
                ObjectNode textPart = contentArray.addObject();
                textPart.put("type", "text");
                textPart.put("text", textPrompt);

                // 添加图片
                for (java.util.Map<String, Object> img : images) {
                    Object urlObj = img.get("url");
                    if (!(urlObj instanceof String imageUrl)) {
                        log.warn("[TextModel] generateWithImages: invalid image url format, skipping");
                        continue;
                    }
                    ObjectNode imgPart = contentArray.addObject();
                    imgPart.put("type", "image_url");
                    ObjectNode imgUrl = imgPart.putObject("image_url");
                    imgUrl.put("url", imageUrl);
                }

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + config.getApiKey());

                HttpEntity<String> entity = new HttpEntity<>(
                        objectMapper.writeValueAsString(requestBody), headers);

                log.info("[TextModel] generateWithImages: model={}, images={}, max_tokens={}, attempt={}/{}",
                        config.getVisionModel() != null ? config.getVisionModel() : config.getModel(),
                        images.size(), maxTokens, attempt + 1, maxRetries + 1);

                RestTemplate rt = proxyConfig.getCurrentRestTemplate();
                ResponseEntity<String> response = gateway.call(
                        com.huawei.hisi.llmgateway.LlmRequest.of("glm-text", "generate_images",
                                config.getVisionModel() != null ? config.getVisionModel() : config.getModel()),
                        () -> rt.exchange(url, HttpMethod.POST, entity, String.class));

                return extractFullTextContent(response.getBody());

            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && attempt < maxRetries) {
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[TextModel] generateWithImages: 限流(429)，第{}次重试，等待{}ms", attempt + 1, delay);
                    sleepQuietly(delay);
                    continue;
                }
                throw new RuntimeException("generateWithImages 调用失败: " + e.getMessage(), e);
            } catch (HttpServerErrorException e) {
                failFastIfPermanentServerError("generateWithImages 调用", e);
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("generateWithImages 调用失败: " + e.getMessage(), e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("generateWithImages 调用失败(IO): " + e.getMessage(), e);
            } catch (Exception e) {
                throw new RuntimeException("generateWithImages 调用失败: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("generateWithImages 调用失败: 超过最大重试次数");
    }

    // ==================== 内部方法 ====================

    private long computeRetryDelay(HttpHeaders headers, long baseDelay, int attempt) {
        if (headers != null) {
            String v = headers.getFirst(HttpHeaders.RETRY_AFTER);
            if (v != null && !v.isBlank()) {
                try {
                    return Long.parseLong(v.trim()) * 1000L;
                } catch (NumberFormatException ignored) {
                    // 回退指数退避
                }
            }
        }
        return baseDelay * (1L << attempt);
    }

    private String buildCodeDescriptionPrompt(String className, String methodName, String signature, String comment) {
        String commentStr = (comment == null || comment.isEmpty()) ? "无" : comment;
        return String.format("""
                你是专业的Java代码语义解析专家，请用简洁精准的中文描述下面Java方法的核心功能、业务意图，不超过50字，不要输出代码。

                类名：%s
                方法名：%s
                签名：%s
                注释：%s

                请直接输出描述，不要有任何额外内容。
                """, className, methodName, signature, commentStr);
    }

    /**
     * 从 chat/completions 响应提取文本内容。
     *
     * <p>兼容推理模型（DeepSeek-R1、Qwen3、GLM-4.7-flashX 等）：
     * 推理模型先在 {@code reasoning_content} 中输出思考链，再在 {@code content} 中输出答案。
     * 当 {@code finish_reason=length}（token 预算耗尽）时，{@code content} 可能为空
     * 而全部输出都在 {@code reasoning_content} 中 —— 此时取其最后一行作为兜底。
     *
     * @return 提取的文本内容，不超过 100 字符
     */
    private String extractTextContent(String response, int maxChars) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new RuntimeException("无法从响应中提取内容: " + truncate(response, 200));
            }

            JsonNode firstChoice = choices.get(0);
            String finishReason = firstChoice.has("finish_reason")
                    ? firstChoice.get("finish_reason").asText() : "unknown";

            JsonNode message = firstChoice.get("message");
            if (message == null) {
                throw new RuntimeException("响应中无 message 字段: " + truncate(response, 200));
            }

            // 1. 优先取 content
            String content = message.has("content") ? message.get("content").asText().trim() : "";

            // 2. content 为空但存在 reasoning_content（推理模型特有），
            //    说明 token 预算被思考链消耗殆尽，取思考链最后一段作为兜底描述
            if (content.isEmpty() && message.has("reasoning_content")) {
                String reasoning = message.get("reasoning_content").asText("").trim();
                if (!reasoning.isEmpty()) {
                    // 取最后一个换行段（通常是最终结论）
                    String lastParagraph = reasoning;
                    int lastNewline = reasoning.lastIndexOf('\n');
                    if (lastNewline >= 0 && lastNewline < reasoning.length() - 1) {
                        String tail = reasoning.substring(lastNewline + 1).trim();
                        if (!tail.isEmpty()) {
                            lastParagraph = tail;
                        }
                    }
                    log.warn("[TextModel] content为空(finish_reason={}), 从reasoning_content兜底提取: {}",
                            finishReason, truncate(lastParagraph, 80));
                    content = lastParagraph;
                }
            }

            // 3. 仍然为空，记录详细诊断
            if (content.isEmpty()) {
                log.error("[TextModel] 提取内容为空! finish_reason={}, message字段={}",
                        finishReason, message.toPrettyString().substring(0, Math.min(message.toPrettyString().length(), 300)));
                throw new RuntimeException("文本生成返回空内容(finish_reason=" + finishReason
                        + ")，可能是 max_tokens(" + config.getMaxTokens() + ") 过小，"
                        + "推理模型思考链消耗了全部 token 预算。建议增大 max_tokens 或切换非推理模型。");
            }

            // 4. finish_reason=length 警告（输出被截断，质量可能下降）
            if ("length".equals(finishReason)) {
                log.warn("[TextModel] finish_reason=length, 输出被截断(当前max_tokens={}), 考虑增大配置",
                        config.getMaxTokens());
            }

            if (content.length() > maxChars) {
                content = truncateChars(content, maxChars);
            }
            return content;

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("解析响应失败: " + e.getMessage(), e);
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 根据模型类型关闭思考模式，避免 reasoning 消耗 token 预算导致 content 为空。
     * GLM-4.5+: thinking: {"type": "disabled"}
     * Qwen3+: chat_template_kwargs: {"enable_thinking": false}
     */
    private void disableThinking(ObjectNode requestBody, String model) {
        if (model != null && model.toLowerCase().contains("qwen")) {
            ObjectNode kwargs = objectMapper.createObjectNode();
            kwargs.put("enable_thinking", false);
            requestBody.set("chat_template_kwargs", kwargs);
        } else {
            ObjectNode thinkingNode = objectMapper.createObjectNode();
            thinkingNode.put("type", "disabled");
            requestBody.set("thinking", thinkingNode);
        }
        // 2026-12-17 真机：deepseek 系模型（网关 deepseek-v4-pro-cc 实测）忽略 thinking:disabled，
        // 仍输出 reasoning_content 消耗 token 预算；该网关按 reasoning_effort=none 关思考
        if (model != null && model.toLowerCase().contains("deepseek")) {
            requestBody.put("reasoning_effort", "none");
        }
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    // ==================== 批量描述生成 ====================

    /** 每方法描述约需的输出 token 数（50 中文字符 ≈ 25-30 tokens） */
    private static final int OUTPUT_TOKENS_PER_DESC = 30;

    /** 对半拆分的最小块：低于该值不再拆，交给调用方逐条降级。 */
    private static final int MIN_SPLIT_ITEMS = 5;

    /**
     * 输入预算分片（P1.3）：每块 ≤ {@code maxItems} 条 且 ≤ {@code maxChars} 字符。
     *
     * <p>条目数与字符数双重上限来自 2026-12-17 真实场景 demo 校准：真实方法体
     * 在 20 条/块时已出现 json 错位（18/20、19/20），15 条/块稳定对齐。
     * 方法体超过 {@code bodyCap} 按截断后的长度计入预算；单方法截断后仍超预算则独占一块。
     * 顺序保持不变，块内方法按原始顺序。
     */
    static List<List<Map<String, String>>> chunkMethodsByInputBudget(
            List<Map<String, String>> methods, int maxItems, int maxChars, int bodyCap) {
        List<List<Map<String, String>>> chunks = new ArrayList<>();
        if (methods == null || methods.isEmpty()) {
            return chunks;
        }
        List<Map<String, String>> cur = new ArrayList<>();
        int curChars = 0;
        for (Map<String, String> m : methods) {
            int cost = methodBlockChars(m, bodyCap);
            if (!cur.isEmpty() && (cur.size() >= maxItems || curChars + cost > maxChars)) {
                chunks.add(cur);
                cur = new ArrayList<>();
                curChars = 0;
            }
            cur.add(m);
            curChars += cost;
        }
        if (!cur.isEmpty()) {
            chunks.add(cur);
        }
        return chunks;
    }

    /** 单方法在批量 prompt 中的字符开销（含标签与缩进，按 bodyCap 截断后的方法体）。 */
    static int methodBlockChars(Map<String, String> m, int bodyCap) {
        String body = m.getOrDefault("methodBody", "无");
        if (body.length() > bodyCap) {
            body = body.substring(0, bodyCap) + "\n// ... (截断)";
        }
        String block = "---\n[] 类名：" + m.getOrDefault("className", "") + "\n"
                + "    方法名：" + m.getOrDefault("methodName", "") + "\n"
                + "    签名：" + m.getOrDefault("signature", "") + "\n"
                + "    注释：" + m.getOrDefault("comment", "无") + "\n"
                + "    方法体：\n    " + body.replace("\n", "\n    ");
        return block.length() + 6;
    }

    /**
     * 重复率检测（P2.7）：对齐成功后重复描述占比超过阈值说明模型在长批中退化为
     * 复制输出，质量已损失，应重分片而不是直接落库。
     */
    static boolean hasExcessiveDuplication(List<String> descriptions, double threshold) {
        if (descriptions == null || descriptions.size() <= 1) {
            return false;
        }
        Map<String, Integer> counts = new HashMap<>();
        for (String d : descriptions) {
            counts.merge(d == null ? "" : d, 1, Integer::sum);
        }
        int dup = 0;
        for (int c : counts.values()) {
            if (c > 1) {
                dup += c - 1;
            }
        }
        return (double) dup / descriptions.size() > threshold;
    }

    /** 按字符数截断（空安全），用于生成文本的长度上限。 */
    static String truncateChars(String s, int maxChars) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.length() <= maxChars ? s : s.substring(0, maxChars);
    }

    /**
     * 批量生成方法描述（输入预算分片 + 逐块降级阶梯）。
     *
     * <p>分片：chunkMethodsByInputBudget（条目上限 + 字符上限，方法体截断）。
     * 块级阶梯：json_object → prompt-only → 对半拆分（最小 5 条）→ 逐条。
     * 每块只有在对齐成功且重复率不超阈值时才返回，否则降级重试，
     * 避免生产旧逻辑「整批错位 → 直接逐条 N 次调用」的灾难路径。
     *
     * @param methods 方法信息列表（className, methodName, signature, comment, methodBody）
     * @param glossary 术语表片段（可为空字符串）
     * @return 与输入顺序一致的描述列表
     */
    public List<String> generateDescriptionsBatch(List<Map<String, String>> methods, String glossary) {
        if (methods == null || methods.isEmpty()) {
            return List.of();
        }
        if (methods.size() == 1) {
            return List.of(generateDescriptionWithBody(
                    methods.get(0).get("className"),
                    methods.get(0).get("methodName"),
                    methods.get(0).get("signature"),
                    methods.get(0).get("methodBody")));
        }

        int maxItems = Math.min(config.getBatchMaxItems(), 200);
        int maxChars = config.getBatchMaxChars();
        int bodyCap = config.getBatchBodyCap();

        List<List<Map<String, String>>> chunks =
                chunkMethodsByInputBudget(methods, maxItems, maxChars, bodyCap);
        if (chunks.size() > 1) {
            log.info("[BATCH-LLM] 输入预算分片: 方法数 {} → {} 块, 块内条数 {}",
                    methods.size(), chunks.size(),
                    chunks.stream().map(List::size).toList());
        }

        List<String> results = new ArrayList<>(methods.size());
        for (List<Map<String, String>> chunk : chunks) {
            long chunkStart = System.currentTimeMillis();
            List<String> chunkDesc = generateChunkDescriptions(chunk, glossary, bodyCap);
            if (chunkDesc == null) {
                // 阶梯耗尽 → 逐条（保留最终兜底，成本已在阶梯内收敛）
                chunkDesc = fallbackToSingle(chunk);
                logPerf(chunk.size(), chunkStart, "fallback-single");
            }
            results.addAll(chunkDesc);
        }
        return results;
    }

    /**
     * 单块降级阶梯：① json_object → ② prompt-only → ③ 对半拆分（≥2×MIN_SPLIT_ITEMS 才拆）。
     * 全部失败返回 null（调用方逐条降级）。对齐成功后做重复率检测（P2.7）。
     */
    private List<String> generateChunkDescriptions(List<Map<String, String>> chunk,
                                                   String glossary, int bodyCap) {
        String prompt = buildBatchPrompt(chunk, glossary, bodyCap);
        String strategy = config.getJsonOutputStrategy();
        double dupThreshold = config.getBatchDupThreshold();

        if (!"prompt-only".equals(strategy)) {
            try {
                String response = generateBatchText(prompt, true);
                List<String> results = extractDescriptions(cleanJsonResponse(response), chunk.size());
                if (results != null && !hasExcessiveDuplication(results, dupThreshold)) {
                    logPerf(chunk.size(), System.currentTimeMillis(), "batch(json)");
                    return results;
                }
                if (results != null) {
                    log.warn("[BATCH-LLM] 描述重复率超阈值({}), 降级 prompt-only", dupThreshold);
                } else {
                    JSON_PARSE_FAILS.incrementAndGet();
                    log.warn("[BATCH-LLM] json_mode 解析失败(jsonParseFailCount={}), resp前500字={}",
                            JSON_PARSE_FAILS.get(), truncate(response, 500));
                }
            } catch (Exception e) {
                log.warn("[BATCH-LLM] json_mode 调用失败: {}", e.getMessage());
            }
        }

        try {
            String response = generateBatchText(prompt, false);
            List<String> results = extractDescriptions(cleanJsonResponse(response), chunk.size());
            if (results != null && !hasExcessiveDuplication(results, dupThreshold)) {
                logPerf(chunk.size(), System.currentTimeMillis(), "batch(prompt-only)");
                return results;
            }
            if (results != null) {
                log.warn("[BATCH-LLM] prompt-only 描述重复率超阈值({})", dupThreshold);
            } else {
                JSON_PARSE_FAILS.incrementAndGet();
                log.warn("[BATCH-LLM] prompt-only 解析失败(jsonParseFailCount={}), resp前500字={}",
                        JSON_PARSE_FAILS.get(), truncate(response, 500));
            }
        } catch (Exception e) {
            log.warn("[BATCH-LLM] prompt-only 调用失败: {}", e.getMessage());
        }

        if (chunk.size() >= MIN_SPLIT_ITEMS * 2) {
            int mid = chunk.size() / 2;
            log.info("[BATCH-LLM] 块对齐失败, 对半拆分: {} → {} + {}",
                    chunk.size(), mid, chunk.size() - mid);
            List<String> left = generateChunkDescriptions(chunk.subList(0, mid), glossary, bodyCap);
            List<String> right = generateChunkDescriptions(chunk.subList(mid, chunk.size()), glossary, bodyCap);
            if (left != null && right != null) {
                List<String> merged = new ArrayList<>(chunk.size());
                merged.addAll(left);
                merged.addAll(right);
                return merged;
            }
        }
        return null;
    }

    private List<String> fallbackToSingle(List<Map<String, String>> methods) {
        List<String> results = new ArrayList<>(methods.size());
        for (Map<String, String> m : methods) {
            results.add(generateDescriptionWithBody(
                    m.get("className"), m.get("methodName"),
                    m.get("signature"), m.get("methodBody")));
        }
        return results;
    }

    private String generateBatchText(String prompt, boolean useJsonMode) {
        int maxRetries = config.getMaxRetries();
        // 批量流量用独立（更长）的退避基数：上游免费档实测 5s 级退避完全无效（2026-12-17）
        long baseDelay = config.getBatchRetryBaseDelayMs();

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                String url = config.getBaseUrl() + "/chat/completions";
                ObjectNode requestBody = objectMapper.createObjectNode();
                requestBody.put("model", config.getModel());
                requestBody.put("temperature", 0.0);
                int effectiveMaxTokens = config.getBatchMaxTokens() > 0
                        ? config.getBatchMaxTokens()
                        : Math.max(config.getMaxTokens(), 2048);
                requestBody.put("max_tokens", effectiveMaxTokens);

                disableThinking(requestBody, config.getModel());

                // json_object 模式
                if (useJsonMode) {
                    ObjectNode rf = requestBody.putObject("response_format");
                    rf.put("type", "json_object");
                }

                ArrayNode messages = requestBody.putArray("messages");
                ObjectNode userMsg = messages.addObject();
                userMsg.put("role", "user");
                userMsg.put("content", prompt);

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + config.getApiKey());

                HttpEntity<String> entity = new HttpEntity<>(
                        objectMapper.writeValueAsString(requestBody), headers);

                log.info("[BATCH-LLM] 批量调用: promptLen={}, attempt={}/{}, jsonMode={}",
                        prompt.length(), attempt + 1, maxRetries + 1, useJsonMode);

                RestTemplate rt = proxyConfig.getCurrentRestTemplate();
                ResponseEntity<String> response = gateway.call(
                        com.huawei.hisi.llmgateway.LlmRequest.batch("glm-text", "batch_description", config.getModel()),
                        () -> rt.exchange(url, HttpMethod.POST, entity, String.class));

                return extractFullTextContent(response.getBody());

            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && attempt < maxRetries) {
                    // 如果 prompt 超长，先切半再重试，而不是原样重试
                    String splitMarker = "\n---\n";
                    int mid = prompt.length() / 2;
                    if (prompt.length() > 2000 && prompt.contains(splitMarker)) {
                        int cut = prompt.lastIndexOf(splitMarker, mid);
                        if (cut > 0 && prompt.indexOf(splitMarker, cut + 1) > 0) {
                            String first = prompt.substring(0, cut);
                            String secondStart = prompt.substring(cut).trim();
                            String second = secondStart.startsWith("---\n")
                                    ? "你是专业的代码语义解析专家。\n" + secondStart
                                    : secondStart;
                            log.warn("[BATCH-LLM] 限流(429)，切半重试: len={} → {} + {}",
                                    prompt.length(), first.length(), second.length());
                            try {
                                String r1 = generateBatchText(first, useJsonMode);
                                String r2 = generateBatchText(second, useJsonMode);
                                return mergeBatchResults(r1, r2);
                            } catch (RuntimeException re) {
                                log.error("[BATCH-LLM] 切半重试失败: {}", re.getMessage());
                            }
                        }
                    }
                    long delay = computeRetryDelay(e.getResponseHeaders(), baseDelay, attempt);
                    log.warn("[BATCH-LLM] 限流(429)，重试等待{}ms", delay);
                    sleepQuietly(delay);
                    continue;
                }
                throw new RuntimeException("批量文本生成失败: " + e.getMessage(), e);
            } catch (HttpServerErrorException e) {
                failFastIfPermanentServerError("批量文本生成", e);
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("批量文本生成失败: " + e.getMessage(), e);
            } catch (ResourceAccessException e) {
                if (attempt < maxRetries) {
                    sleepQuietly(baseDelay * (1L << attempt));
                    continue;
                }
                throw new RuntimeException("批量文本生成失败(IO): " + e.getMessage(), e);
            } catch (Exception e) {
                throw new RuntimeException("批量文本生成失败: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("批量文本生成失败: 超过最大重试次数");
    }

    /**
     * 合并两个 JSON 批处理结果中的 descriptions 数组。
     */
    private String mergeBatchResults(String r1, String r2) {
        try {
            JsonNode n1 = objectMapper.readTree(r1);
            JsonNode n2 = objectMapper.readTree(r2);
            var arr1 = n1.has("descriptions") ? n1.get("descriptions") : n1;
            var arr2 = n2.has("descriptions") ? n2.get("descriptions") : n2;
            ArrayNode merged = objectMapper.createArrayNode();
            if (arr1.isArray()) arr1.forEach(merged::add);
            if (arr2.isArray()) arr2.forEach(merged::add);
            ObjectNode result = objectMapper.createObjectNode();
            result.set("descriptions", merged);
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            log.warn("[BATCH-LLM] merge 失败: {}", e.getMessage());
            return r1; // 至少返回第一部分
        }
    }

    /**
     * 构建批量 prompt 模板（方法体默认截断 2000 字符，与单条路径一致）。
     * 编号格式 [0] [1] ... + 强约束禁止错位 + 1 个示例。
     */
    static String buildBatchPrompt(List<Map<String, String>> methods, String glossary) {
        return buildBatchPrompt(methods, glossary, 2000);
    }

    /**
     * 构建批量 prompt 模板（可指定方法体截断上限，0/负数表示不截断）。
     */
    static String buildBatchPrompt(List<Map<String, String>> methods, String glossary, int bodyCap) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("你是专业的代码语义解析专家。请为以下方法列表中的每个方法生成一句中文描述（50字以内）。\n\n");
        sb.append("## 规则\n");
        sb.append("1. 分析方法体实际行为，以方法体为准（注释可能过时）\n");
        sb.append("2. 不要输出代码或实现细节\n");
        if (glossary != null && !glossary.isBlank()) {
            sb.append(glossary).append("\n");
        }
        sb.append("\n## 方法列表（共 ").append(methods.size()).append(" 个）\n");

        for (int i = 0; i < methods.size(); i++) {
            Map<String, String> m = methods.get(i);
            sb.append("---\n");
            sb.append("[").append(i).append("] 类名：").append(m.get("className")).append("\n");
            sb.append("    方法名：").append(m.get("methodName")).append("\n");
            sb.append("    签名：").append(m.getOrDefault("signature", "")).append("\n");
            sb.append("    注释：").append(m.getOrDefault("comment", "无")).append("\n");
            String body = m.getOrDefault("methodBody", "无");
            if (bodyCap > 0 && body.length() > bodyCap) {
                body = body.substring(0, bodyCap) + "\n// ... (截断)";
            }
            sb.append("    方法体：\n    ").append(body.replace("\n", "\n    ")).append("\n");
        }

        sb.append("\n## 输出格式（严格遵守，违反将导致解析失败）\n");
        sb.append("你的回答只允许包含一个 JSON 对象，除此之外不得有任何内容。\n");
        sb.append("回答的第一个字符必须是 {，最后一个字符必须是 }。\n");
        sb.append("返回一个 JSON 对象：{\"descriptions\": [\"描述0\", \"描述1\", ...]}\n");
        sb.append("\"descriptions\" 数组长度必须 = ").append(methods.size()).append("。\n");
        sb.append("数组的第 i 个元素必须是编号 [i] 的方法的描述。\n");
        sb.append("禁止跳位、错位、多输出或少输出。\n");
        sb.append("禁止输出 JSON 以外的任何内容：禁止 markdown 代码块（```）、禁止任何解释/说明文字、禁止重复问题、禁止添加字段。\n\n");
        sb.append("示例（count=").append(Math.min(methods.size(), 3)).append("）：\n");
        sb.append("{\"descriptions\": [\"描述0\", \"描述1\", \"描述2\"]}");

        return sb.toString();
    }

    /**
     * 从 LLM 响应中提取描述列表。
     * 优先从 {"descriptions": [...]} 中提取，兼容旧格式的裸 JSON 数组。
     * package-private 供单测直调。
     */
    static List<String> extractDescriptions(String response, int expectedCount) {
        try {
            JsonNode root = new ObjectMapper().readTree(response);
            if (root.has("descriptions") && root.get("descriptions").isArray()) {
                JsonNode arr = root.get("descriptions");
                if (arr.size() == expectedCount) {
                    List<String> results = new ArrayList<>(expectedCount);
                    for (JsonNode n : arr) {
                        results.add(n.asText());
                    }
                    return results;
                }
            }
            if (root.isArray() && root.size() == expectedCount) {
                List<String> results = new ArrayList<>(expectedCount);
                for (JsonNode n : root) {
                    results.add(n.asText());
                }
                return results;
            }
        } catch (Exception e) {
            // fall through
        }
        return null;
    }

    /** 去除 markdown ```json fence */
    private static String stripMarkdownFence(String response) {
        if (response == null) return "";
        String s = response.trim();
        if (s.startsWith("```")) {
            int start = s.indexOf('\n');
            int end = s.lastIndexOf("```");
            if (start >= 0 && end > start) {
                return s.substring(start + 1, end).trim();
            }
        }
        return response;
    }

    /**
     * 容错清洗：模型夹带解释文字 / markdown fence / 前后缀杂讯时，尽量救回 JSON 主体。
     * 依次尝试：去 fence → 截取第一个 { 到最后一个 }（对象）→ 截取第一个 [ 到最后一个 ]（数组）→ 原样。
     * 仍解析不出就返回清洗后的文本，由调用方判定失败并降级。
     */
    public static String cleanJsonResponse(String response) {
        if (response == null || response.isBlank()) {
            return "";
        }
        String cleaned = stripMarkdownFence(response);
        // 去掉 fence 后如果还残留代码块标记（模型输出多个 fence 或行内 ```json）
        cleaned = cleaned.replaceAll("```json\\s*", "").replaceAll("```\\s*", "");
        String trimmed = cleaned.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        // 对象形态：截取第一个 { 到最后一个 }（干净对象原样返回；含数组字段时也必须走这里，
        // 否则落到数组分支会把「points 数组 + skippedNotes 数组」这种跨数组的子串当结果）
        int objStart = trimmed.indexOf('{');
        int objEnd = trimmed.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) {
            return trimmed.substring(objStart, objEnd + 1);
        }
        // 数组形态：截取第一个 [ 到最后一个 ]
        int arrStart = trimmed.indexOf('[');
        int arrEnd = trimmed.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart) {
            String candidate = trimmed.substring(arrStart, arrEnd + 1);
            if (!candidate.equals(trimmed)) {
                return candidate;
            }
        }
        return cleaned;
    }

    /** 记录批量 vs 单条的耗时对比 */
    private void logPerf(int methodCount, long batchStartMs, String strategy) {
        long elapsed = System.currentTimeMillis() - batchStartMs;
        long perMethod = elapsed / methodCount;
        log.info("[BATCH-PERF] strategy={} methods={} elapsed={}ms perMethod={}ms",
                strategy, methodCount, elapsed, perMethod);
    }
}
