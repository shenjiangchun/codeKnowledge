package com.huawei.hisi.llmgateway;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@DisplayName("LlmProxyController")
class LlmProxyControllerTest {

    private LlmGateway gateway;
    private LlmProxyController controller;
    private MockRestServiceServer upstream;

    @BeforeEach
    void setUp() {
        LlmGatewayProperties props = new LlmGatewayProperties();
        // 测试里冷却秒数设 0：上游 429 后的「等冷却重发」立即进行，不拖慢用例
        props.getChannels().get("gw-claude").setCooldownBaseSeconds(0);
        props.getChannels().get("gw-claude").setCooldownMaxSeconds(0);
        gateway = new LlmGateway(props,
                new LlmCallRecorder(new org.springframework.jdbc.core.JdbcTemplate()));
        controller = new LlmProxyController(gateway, props, "http://upstream.example/v1", "real-key");
        // 换掉内部 RestTemplate，绑定 MockRestServiceServer
        RestTemplate mockRt = new RestTemplate();
        upstream = MockRestServiceServer.bindTo(mockRt).build();
        ReflectionTestUtils.setField(controller, "restTemplate", mockRt);
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/llm-proxy/v1/messages");
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("x-api-key", controller.proxyToken());
        req.addHeader("anthropic-version", "2023-06-01");
        req.setContentType("application/json");
        req.setContent("{\"model\":\"x\",\"stream\":true}".getBytes());
        return req;
    }

    @Test
    @DisplayName("非回环连接 403")
    void nonLoopbackForbidden() throws Exception {
        MockHttpServletRequest req = request();
        req.setRemoteAddr("203.0.113.9");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);
        assertThat(resp.getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("错误代理令牌 401")
    void badTokenUnauthorized() throws Exception {
        MockHttpServletRequest req = request();
        req.removeHeader("x-api-key");
        req.addHeader("x-api-key", "wrong");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);
        assertThat(resp.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("流式转发：上游 SSE 逐块到达响应体，x-api-key 换成真密钥")
    void streamsUpstreamSse() throws Exception {
        String sse = "event: message_start\ndata: {\"type\":\"message_start\"}\n\n"
                + "event: message_delta\ndata: {\"type\":\"message_delta\"}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        upstream.expect(requestTo("http://upstream.example/v1/messages?beta=true"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "real-key"))
                .andExpect(header("anthropic-version", "2023-06-01"))
                .andRespond(withSuccess(sse, MediaType.parseMediaType("text/event-stream")));

        MockHttpServletRequest req = request();
        req.setQueryString("beta=true");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);

        assertThat(resp.getStatus()).isEqualTo(200);
        assertThat(resp.getContentAsString()).contains("message_stop");
        upstream.verify();
    }

    @Test
    @DisplayName("上游 429：等待冷却重发一次，仍 429 则返回带 Retry-After 的 429")
    void upstream429RetriedOnceThenRateLimit() throws Exception {
        upstream.expect(requestTo("http://upstream.example/v1/messages?beta=true"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS));
        upstream.expect(requestTo("http://upstream.example/v1/messages?beta=true"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS));

        MockHttpServletRequest req = request();
        req.setQueryString("beta=true");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);

        assertThat(resp.getStatus()).isEqualTo(429);
        assertThat(resp.getHeader("Retry-After")).isEqualTo("20");
        assertThat(resp.getContentType()).containsIgnoringCase("UTF-8");
        assertThat(resp.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("上游限流");
        upstream.verify();
    }

    @Test
    @DisplayName("上游 400/1210（不支持关闭思考）：原样透传 400 与原始 UTF-8 JSON，不改写 502 也不乱码")
    void upstream400ThinkingRefusedPassedThroughVerbatim() throws Exception {
        String upstreamBody = "{\"type\":\"error\",\"error\":{\"type\":\"1210\",\"message\":\"该模型始终思考，不支持关闭思考\"}}";
        upstream.expect(requestTo("http://upstream.example/v1/messages?beta=true"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(upstreamBody.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        MockHttpServletRequest req = request();
        req.setQueryString("beta=true");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);

        assertThat(resp.getStatus()).isEqualTo(400);
        assertThat(resp.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(upstreamBody);
        upstream.verify();
    }

    @Test
    @DisplayName("上游 500：原样透传状态码与原始错误体")
    void upstream500PassedThroughVerbatim() throws Exception {
        String upstreamBody = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"upstream overloaded\"}}";
        upstream.expect(requestTo("http://upstream.example/v1/messages"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(upstreamBody.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        MockHttpServletRequest req = request();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);

        assertThat(resp.getStatus()).isEqualTo(500);
        assertThat(resp.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(upstreamBody);
        upstream.verify();
    }

    @Test
    @DisplayName("REL-1：请求体超过上限返回 413，不进入转发放大内存")
    void requestBodyTooLargeRejected() throws Exception {
        ReflectionTestUtils.setField(controller, "maxRequestBodyBytes", 8L);
        MockHttpServletRequest req = request();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.messages(req, resp);
        assertThat(resp.getStatus()).isEqualTo(413);
        assertThat(resp.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("请求体超过上限");
    }

    @Test
    @DisplayName("REL-1：上游转发默认带 connect/read 超时（不再是 new RestTemplate() 无限等）")
    void upstreamRestTemplateHasTimeouts() throws Exception {
        LlmGatewayProperties props = new LlmGatewayProperties();
        LlmProxyController withProxy = new LlmProxyController(
                gateway, props, "", "http://upstream.example/v1", "k", new com.huawei.hisi.config.ProxyConfig());
        RestTemplate rt = (RestTemplate) ReflectionTestUtils.getField(withProxy, "restTemplate");
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                (org.springframework.http.client.SimpleClientHttpRequestFactory) rt.getRequestFactory();
        java.lang.reflect.Field connect = org.springframework.http.client.SimpleClientHttpRequestFactory.class
                .getDeclaredField("connectTimeout");
        java.lang.reflect.Field read = org.springframework.http.client.SimpleClientHttpRequestFactory.class
                .getDeclaredField("readTimeout");
        connect.setAccessible(true);
        read.setAccessible(true);
        assertThat(((Number) connect.get(factory)).intValue()).isEqualTo(LlmProxyController.DEFAULT_CONNECT_TIMEOUT_MS);
        assertThat(((Number) read.get(factory)).intValue()).isEqualTo(LlmProxyController.DEFAULT_READ_TIMEOUT_MS);
    }

    @Test
    @DisplayName("上游地址优先级：piagent.model-base-url 优先于 anthropic.base-url")
    void piModelBaseUrlTakesPrecedenceOverAnthropicBaseUrl() {
        LlmGatewayProperties props = new LlmGatewayProperties();
        LlmProxyController custom = new LlmProxyController(
                gateway, props, "http://pi-gw.internal:9999", "http://anthropic-fallback.example", "k");
        assertThat(ReflectionTestUtils.getField(custom, "upstreamUrl"))
                .isEqualTo("http://pi-gw.internal:9999/v1/messages");
    }
}
