package com.huawei.hisi.llmgateway;

import com.huawei.hisi.config.ProxyConfig;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.ResponseExtractor;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * pi 子进程的模型出口代理：把 pi 的 anthropic-messages 请求（永远流式 SSE）转到
 * 本机回环，由后端统一做通道限流、429 冷却与上游转发。
 *
 * <ul>
 *   <li>路径必须精确匹配 {@code /api/llm-proxy/v1/messages}：pi 的拼接规则是
 *       {@code baseUrl + "/v1/messages?beta=true"}。</li>
 *   <li>只接受本机回环连接；{@code x-api-key} 为后端启动时生成的代理令牌，
 *       真实上游密钥只留在本进程，不再以明文进 pi 子进程环境。</li>
 *   <li>流式转发：逐块写响应并 flush；客户端断开（写出 IOException）即中止上游。</li>
 *   <li>显式状态码：排队/冷却 429+Retry-After，上游失败 502，密钥错 401，非回环 403。
 *       {@code GlobalExceptionHandler} 会把异常包成 500+JSON，而 pi 视 500 为可重试，
 *       所以本端点绝不抛异常。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/llm-proxy")
public class LlmProxyController {

    private static final Logger log = LoggerFactory.getLogger(LlmProxyController.class);
    /** 请求映射路径：pi 的拼接规则是 baseUrl + "/v1/messages?beta=true"。 */
    private static final String MESSAGES_PATH = "/v1/messages";
    /** 2026-12-30 REL-1：上游转发必须有超时与上限，否则卡流会永久占住 Tomcat 线程与在途许可。 */
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 120_000;
    static final long DEFAULT_MAX_BODY_BYTES = 16L * 1024 * 1024;
    static final long DEFAULT_MAX_STREAM_MS = 10 * 60 * 1000L;

    private final LlmGateway gateway;
    private final LlmGatewayProperties properties;
    private final RestTemplate restTemplate;
    private final String upstreamUrl;
    private final String upstreamApiKey;
    private final byte[] proxyToken;
    /** 单次请求体读取上限（超过返回 413）——防止无界 readAllBytes 打爆堆。测试可反射调小。 */
    long maxRequestBodyBytes = DEFAULT_MAX_BODY_BYTES;
    /** 单次流式转发的总时长上限（毫秒）——防止上游慢速滴流无限占用线程。 */
    long maxStreamDurationMs = DEFAULT_MAX_STREAM_MS;

    @Autowired
    public LlmProxyController(LlmGateway gateway,
                              LlmGatewayProperties properties,
                              @Value("${piagent.model-base-url:}") String piModelBaseUrl,
                              @Value("${anthropic.base-url:}") String anthropicBaseUrl,
                              @Value("${anthropic.api-key:}") String anthropicApiKey,
                              ObjectProvider<ProxyConfig> proxyConfigProvider,
                              @Value("${llm.proxy.connect-timeout-ms:10000}") int connectTimeoutMs,
                              @Value("${llm.proxy.read-timeout-ms:120000}") int readTimeoutMs,
                              @Value("${llm.proxy.max-body-bytes:16777216}") long maxRequestBodyBytes,
                              @Value("${llm.proxy.max-stream-seconds:600}") long maxStreamSeconds) {
        this(gateway, properties, piModelBaseUrl, anthropicBaseUrl, anthropicApiKey,
                proxyConfigProvider == null ? null : proxyConfigProvider.getIfAvailable(),
                connectTimeoutMs, readTimeoutMs, maxRequestBodyBytes, maxStreamSeconds * 1000L);
    }

    /** 供单测使用的四参构造器（无代理配置，使用默认超时/上限）。 */
    LlmProxyController(LlmGateway gateway,
                       LlmGatewayProperties properties,
                       String anthropicBaseUrl,
                       String anthropicApiKey) {
        this(gateway, properties, "", anthropicBaseUrl, anthropicApiKey, (ProxyConfig) null,
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_STREAM_MS);
    }

    /** 供单测使用的五参构造器（piagent.model-base-url 优先语义测试）。 */
    LlmProxyController(LlmGateway gateway,
                       LlmGatewayProperties properties,
                       String piModelBaseUrl,
                       String anthropicBaseUrl,
                       String anthropicApiKey) {
        this(gateway, properties, piModelBaseUrl, anthropicBaseUrl, anthropicApiKey, (ProxyConfig) null,
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_STREAM_MS);
    }

    /** 供单测验证代理配置复用路径。 */
    LlmProxyController(LlmGateway gateway,
                       LlmGatewayProperties properties,
                       String piModelBaseUrl,
                       String anthropicBaseUrl,
                       String anthropicApiKey,
                       ProxyConfig proxyConfig) {
        this(gateway, properties, piModelBaseUrl, anthropicBaseUrl, anthropicApiKey, proxyConfig,
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_STREAM_MS);
    }

    private LlmProxyController(LlmGateway gateway,
                               LlmGatewayProperties properties,
                               String piModelBaseUrl,
                               String anthropicBaseUrl,
                               String anthropicApiKey,
                               ProxyConfig proxyConfig,
                               int connectTimeoutMs,
                               int readTimeoutMs,
                               long maxRequestBodyBytes,
                               long maxStreamDurationMs) {
        this.gateway = gateway;
        this.properties = properties;
        this.upstreamApiKey = anthropicApiKey == null ? "" : anthropicApiKey;
        // REL-1：复用 ProxyConfig 的代理/SSL 逻辑并设置连接/读超时（原 new RestTemplate() 无任何超时）
        if (proxyConfig != null) {
            this.restTemplate = proxyConfig.buildRestTemplate(connectTimeoutMs, readTimeoutMs);
        } else {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(connectTimeoutMs);
            factory.setReadTimeout(readTimeoutMs);
            this.restTemplate = new RestTemplate(factory);
        }
        this.maxRequestBodyBytes = Math.max(1L, maxRequestBodyBytes);
        this.maxStreamDurationMs = Math.max(1_000L, maxStreamDurationMs);
        // 与 PiAgentInstaller 保持同一配置口径：优先 piagent.model-base-url，为空再回退 anthropic.base-url
        String configuredUrl = (piModelBaseUrl != null && !piModelBaseUrl.isBlank())
                ? piModelBaseUrl : anthropicBaseUrl;
        this.upstreamUrl = resolveUpstream(configuredUrl);
        this.proxyToken = randomToken();
    }

    /** pi 进程要用作 {@code HISI_LLM_KEY} 的代理令牌（不落盘，只经子进程环境传递）。 */
    public String proxyToken() {
        return new String(proxyToken, java.nio.charset.StandardCharsets.UTF_8);
    }

    @PostConstruct
    void logActivation() {
        log.info("[LlmProxy] upstream={} proxyEnabled={}", upstreamUrl, properties.isProxyEnabled());
    }

    @RequestMapping(MESSAGES_PATH)
    public void messages(HttpServletRequest req, HttpServletResponse resp) {
        if (!isLoopback(req)) {
            error(resp, 403, "forbidden", "仅接受本机回环连接");
            return;
        }
        String presented = req.getHeader("x-api-key");
        if (!tokenMatches(presented)) {
            error(resp, 401, "authentication_error", "无效的代理令牌");
            return;
        }

        byte[] body;
        try {
            body = readBodyLimited(req.getInputStream(), maxRequestBodyBytes);
        } catch (BodyTooLargeException e) {
            error(resp, 413, "request_too_large", "请求体超过上限（" + maxRequestBodyBytes + " 字节）");
            return;
        } catch (IOException e) {
            error(resp, 400, "invalid_request_error", "读取请求体失败");
            return;
        }

        String query = req.getQueryString() == null ? "" : ("?" + req.getQueryString());
        try {
            // 准入 + 上游转发（429 由网关记录冷却后原样重抛，代理等冷却过去再自己重发一次）
            gateway.call(
                    com.huawei.hisi.llmgateway.LlmRequest.of("gw-claude", "pi_proxy", ""),
                    () -> {
                        forward(body, copyHeaders(req), resp, query);
                        return null;
                    });
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 429) {
                log.warn("[LlmProxy] 上游 429，等待冷却后重发一次");
                try {
                    gateway.call(
                            com.huawei.hisi.llmgateway.LlmRequest.of("gw-claude", "pi_proxy_retry", ""),
                            () -> {
                                forward(body, copyHeaders(req), resp, query);
                                return null;
                            });
                } catch (RestClientResponseException retryE) {
                    if (retryE.getStatusCode().value() == 429) {
                        resp.setHeader("Retry-After", "20");
                        error(resp, 429, "rate_limit_error", "上游限流");
                        return;
                    }
                    passthroughError(resp, retryE);
                } catch (ResourceAccessException retryEx) {
                    error(resp, 504, "timeout_error", "上游连接超时");
                } catch (RuntimeException retryEx) {
                    error(resp, 502, "api_error", "上游失败：" + retryEx.getMessage());
                }
                return;
            }
            // 非 429 的上游 HTTP 错误（如 400/1210「不支持关闭思考」、401、413、5xx）：
            // 原样透传状态码、Content-Type 与响应体，不改写成 502 也不丢正文，
            // 让 pi 与 PiAgentLlmClient 按上游真实错误码自愈。
            passthroughError(resp, e);
        } catch (ResourceAccessException e) {
            error(resp, 504, "timeout_error", "上游连接超时");
        } catch (Exception e) {
            error(resp, 502, "api_error", "代理失败：" + e.getMessage());
        }
    }

    /** 流式转发：逐块写输出并 flush；客户端断开（写出 IOException）即中止上游读取。 */
    private void forward(byte[] body, HttpHeaders headers, HttpServletResponse resp, String query) {
        long streamDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxStreamDurationMs);
        restTemplate.execute(upstreamUrl + query, HttpMethod.POST, request -> {
            HttpHeaders h = new HttpHeaders();
            headers.forEach((k, v) -> h.put(k, new java.util.ArrayList<>(v)));
            h.set("x-api-key", upstreamApiKey);
            request.getHeaders().putAll(h);
            request.getBody().write(body);
        }, (ResponseExtractor<Void>) response -> {
            resp.setStatus(response.getStatusCode().value());
            String ct = response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
            if (ct != null) {
                resp.setContentType(ct);
            }
            try (InputStream in = response.getBody();
                 OutputStream out = resp.getOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (System.nanoTime() > streamDeadlineNanos) {
                        throw new IOException("上游流式响应超过最长转发时限 " + maxStreamDurationMs + "ms");
                    }
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
            return null;
        });
    }

    /** 请求体读取器：超过 maxBytes 直接抛 {@link BodyTooLargeException}，不把超限正文装进内存。 */
    static byte[] readBodyLimited(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new BodyTooLargeException();
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException() {
            super("request body too large");
        }
    }

    private HttpHeaders copyHeaders(HttpServletRequest req) {
        HttpHeaders headers = new HttpHeaders();
        Enumeration<String> names = req.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("anthropic")) {
                headers.addAll(name, java.util.Collections.list(req.getHeaders(name)));
            }
        }
        String ct = req.getContentType();
        if (ct != null && !ct.isBlank()) {
            headers.set(HttpHeaders.CONTENT_TYPE, ct);
        }
        // 去掉 Accept-Encoding：JDK 客户端不会透明解压，gzip 会原样转给 pi
        headers.remove(HttpHeaders.ACCEPT_ENCODING);
        return headers;
    }

    private static String resolveUpstream(String baseUrl) {
        String effective = (baseUrl == null || baseUrl.isBlank())
                ? "http://1.95.145.190:8888" : baseUrl.trim();
        if (effective.endsWith("/")) {
            effective = effective.substring(0, effective.length() - 1);
        }
        return effective.endsWith("/v1") ? effective + "/messages" : effective + "/v1/messages";
    }

    private static boolean isLoopback(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        if (remote == null) return false;
        if ("127.0.0.1".equals(remote) || "0:0:0:0:0:0:0:1".equals(remote) || "::1".equals(remote)) {
            return true;
        }
        try {
            return InetAddress.getByName(remote).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private boolean tokenMatches(String presented) {
        if (presented == null || presented.isBlank()) return false;
        return MessageDigest.isEqual(presented.getBytes(java.nio.charset.StandardCharsets.UTF_8), proxyToken);
    }

    private static byte[] randomToken() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return java.util.HexFormat.of().formatHex(raw).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 透传上游非 429 HTTP 错误：保留真实状态码、Content-Type 与原始字节，不篡改错误语义。 */
    private static void passthroughError(HttpServletResponse resp, RestClientResponseException e) {
        if (resp.isCommitted()) return;
        byte[] raw = e.getResponseBodyAsByteArray();
        if (raw.length == 0) {
            error(resp, e.getStatusCode().value(), "api_error", "上游错误 " + e.getStatusCode().value());
            return;
        }
        resp.setStatus(e.getStatusCode().value());
        HttpHeaders headers = e.getResponseHeaders();
        String ct = headers == null ? null : headers.getFirst(HttpHeaders.CONTENT_TYPE);
        resp.setContentType((ct != null && !ct.isBlank()) ? ct : "application/json;charset=UTF-8");
        try {
            OutputStream out = resp.getOutputStream();
            out.write(raw);
            out.flush();
        } catch (IOException ignored) {
            // 客户端已断开
        }
    }

    private static void error(HttpServletResponse resp, int status, String type, String message) {
        if (resp.isCommitted()) return;
        resp.setStatus(status);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentType("application/json;charset=UTF-8");
        try {
            String safeMsg = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "'");
            resp.getWriter().write("{\"type\":\"error\",\"error\":{\"type\":\""
                    + type + "\",\"message\":\"" + safeMsg + "\"}}");
        } catch (IOException ignored) {
            // 客户端已断开
        }
    }
}
