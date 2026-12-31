package com.huawei.hisi.service;

import com.huawei.hisi.config.ProxyConfig;
import com.huawei.hisi.config.TextModelConfig;
import com.huawei.hisi.llmgateway.LlmGateway;
import com.huawei.hisi.llmgateway.LlmRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * UnifiedTextService 特征测试（历史零覆盖，重构网关前置补上）：
 * 成功提取 / 429 Retry-After 重试 / 429 重试耗尽抛错。网关用 mock 直通。
 */
@DisplayName("UnifiedTextService 特征测试")
class UnifiedTextServiceTest {

    private static final String CONTENT_RESPONSE = """
            {"choices":[{"message":{"content":"方法描述"},"finish_reason":"stop"}]}
            """;

    private TextModelConfig config;
    private ProxyConfig proxyConfig;
    private UnifiedTextService service;
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        config = new TextModelConfig();
        config.setApiKey("test-key");
        config.setBaseUrl("https://text.example/v4");
        config.setModel("test-model");
        config.setMaxRetries(2);
        config.setRetryBaseDelayMs(10);

        proxyConfig = mock(ProxyConfig.class);
        RestTemplate rt = new RestTemplate();
        when(proxyConfig.getCurrentRestTemplate()).thenReturn(rt);
        server = MockRestServiceServer.bindTo(rt).build();

        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.call(any(LlmRequest.class), any()))
                .thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());

        service = new UnifiedTextService(config, proxyConfig, gateway);
    }

    @Test
    @DisplayName("成功调用提取 content 文本")
    void successExtractsContent() {
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(CONTENT_RESPONSE, MediaType.APPLICATION_JSON));

        String out = service.generateText("描述这个方法");
        assertThat(out).isEqualTo("方法描述");
        server.verify();
    }

    @Test
    @DisplayName("429 按 Retry-After 重试后成功")
    void retries429WithRetryAfter() {
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header("Retry-After", "1")
                        .body("rate limited"));
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withSuccess(CONTENT_RESPONSE, MediaType.APPLICATION_JSON));

        String out = service.generateText("描述这个方法");
        assertThat(out).isEqualTo("方法描述");
        server.verify();
    }

    @Test
    @DisplayName("429 重试耗尽抛异常")
    void exhausts429Retries() {
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("rate limited"));
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("rate limited"));
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("rate limited"));

        assertThatThrownBy(() -> service.generateText("x"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("文本生成失败");
        server.verify();
    }

    @Test
    @DisplayName("503 model_not_found 是永久性配置错误：不重试，只请求一次就抛错（D2）")
    void doesNotRetryPermanentModelNotFound() {
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":\"model_not_found\",\"message\":\"No available channel for model GLM-4.7-Flash\"}}"));

        assertThatThrownBy(() -> service.generateText("x"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("配置错误");
        server.verify();
        assertThat(UnifiedTextService.isPermanentServerError("{\"error\":{\"code\":\"model_not_found\"}}")).isTrue();
        assertThat(UnifiedTextService.isPermanentServerError("upstream overloaded, retry later")).isFalse();
        assertThat(UnifiedTextService.isPermanentServerError(null)).isFalse();
    }

    @Test
    @DisplayName("finish_reason=length 时以 2x max_tokens 重试并合并结果")
    void retriesOnFinishReasonLength() {
        config.setMaxTokens(512);
        String truncated = """
                {"choices":[{"message":{"content":"首轮被截断"},"finish_reason":"length"}]}
                """;
        String full = """
                {"choices":[{"message":{"content":"完整描述"},"finish_reason":"stop"}]}
                """;
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withSuccess(truncated, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://text.example/v4/chat/completions"))
                .andRespond(withSuccess(full, MediaType.APPLICATION_JSON));

        String out = service.generateText("长方法描述");
        assertThat(out).isEqualTo("完整描述");
        server.verify();
    }
}
