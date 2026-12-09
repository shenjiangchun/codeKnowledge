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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/apm/dev/register-session} 是调试钩子：非 dev 环境下不存在（404），且不会登记会话。
 * dev 环境下的行为见 {@link ApmControllerDevEndpointDevProfileTest}。
 */
@WebMvcTest(controllers = ApmController.class)
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("nondev")
class ApmControllerDevEndpointTest {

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
    @DisplayName("非 dev 环境：调试钩子不存在（404），且不登记会话")
    void nonDevProfile_hidesEndpoint() throws Exception {
        mockMvc.perform(post("/api/apm/dev/register-session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serviceName\":\"order-service\",\"projectPath\":\"/repo/order\"}"))
                .andExpect(status().isNotFound());

        verifyNoInteractions(spanIngestionService);
    }
}
