package com.huawei.hisi.apm.controller;

import com.huawei.hisi.apm.service.ApmDebugService;
import com.huawei.hisi.apm.service.SpanIngestionService;
import com.huawei.hisi.config.AdminOnlyInterceptor;
import com.huawei.hisi.config.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * dev 环境下 {@code POST /api/apm/dev/register-session} 照常开放：登记外部启动的被测进程会话。
 * 非 dev 环境下该端点 404，见 {@link ApmControllerDevEndpointTest}。
 */
@WebMvcTest(controllers = ApmController.class)
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("dev")
class ApmControllerDevEndpointDevProfileTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ApmDebugService apmDebugService;

    @MockBean
    private SpanIngestionService spanIngestionService;

    // 切片里 WebMvcConfigurer（CorsConfig）要注入拦截器；鉴权本身不在本用例范围
    @MockBean
    private AdminOnlyInterceptor adminOnlyInterceptor;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    @BeforeEach
    void setUp() throws Exception {
        when(adminOnlyInterceptor.preHandle(any(), any(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("dev 环境：登记会话，默认 sessionId 为 dev-<serviceName>")
    void devProfile_registersSession() throws Exception {
        mockMvc.perform(post("/api/apm/dev/register-session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serviceName\":\"order-service\",\"projectPath\":\"/repo/order\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.sessionId").value("dev-order-service"));

        verify(spanIngestionService).registerSession("order-service", "dev-order-service", "/repo/order");
    }

    @Test
    @DisplayName("dev 环境：缺 serviceName 仍是 HTTP 200 + code=400（原有返回约定不变）")
    void devProfile_missingServiceName_keepsResponseConvention() throws Exception {
        mockMvc.perform(post("/api/apm/dev/register-session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectPath\":\"/repo/order\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(spanIngestionService);
    }
}
