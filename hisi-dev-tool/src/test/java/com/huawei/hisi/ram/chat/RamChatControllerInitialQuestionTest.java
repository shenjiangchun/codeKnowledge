package com.huawei.hisi.ram.chat;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

/**
 * 建会话带首问（项目列表「代码分析 / 影响分析」入口）：首轮必须在后台起，接口立即返回。
 *
 * <p>2026-12-14 真机实测：同步跑完整轮约 160 秒，超过前端 120 秒超时，用户看到
 * 「创建分析会话失败」，而会话其实已建好。</p>
 */
@WebMvcTest(controllers = RamChatController.class,
        excludeAutoConfiguration = {
                SecurityAutoConfiguration.class,
                SecurityFilterAutoConfiguration.class
        })
@DisplayName("RamChatController 首问异步启动")
class RamChatControllerInitialQuestionTest {

    private MockMvc mockMvc;

    @Autowired private WebApplicationContext wac;

    @MockBean private AgentSessionRepository sessionRepository;
    @MockBean private AgentEventRepository eventRepository;
    @MockBean private RamChatOrchestrator orchestrator;
    @MockBean private TurnRegistry turnRegistry;
    @MockBean private RamChatWebSocketHandler wsHandler;
    @MockBean private com.huawei.hisi.config.JwtTokenProvider jwtTokenProvider;

    /** MockMvc 无 JwtAuthFilter：给每个请求预置 ADMIN 身份，这组用例只测首问怎么起。 */
    @BeforeEach
    void setUp() {
        RequestPostProcessor asAdmin = request -> {
            request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("tester", "ADMIN"));
            return request;
        };
        mockMvc = webAppContextSetup(wac).defaultRequest(post("/").with(asAdmin)).build();
    }

    @Test
    @DisplayName("带首问：会话先落库并立即返回 sessionId，首轮交给 startTurnAsync")
    void createSession_withInitialQuestion_startsTurnAsync() throws Exception {
        AgentSession saved = AgentSession.newRunning("ram-chat", SessionType.STATUS);
        saved.setId(77L);
        when(sessionRepository.save(any(AgentSession.class))).thenReturn(saved);
        when(orchestrator.startTurnAsync(anyLong(), anyString(), anyList())).thenReturn("turn-1");

        mockMvc.perform(post("/api/ram/chat/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectPaths\":[\"C:/repo\"],\"projectName\":\"repo\",\"initialQuestion\":\"分析以下 Git 提交\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.sessionId").value("77"));

        verify(orchestrator).startTurnAsync(77L, "分析以下 Git 提交", List.of("C:/repo"));
        verify(orchestrator, never()).runTurn(anyLong(), anyString(), anyList());
    }

    @Test
    @DisplayName("不带首问：只建会话，不起任何一轮")
    void createSession_withoutInitialQuestion_doesNotStartTurn() throws Exception {
        AgentSession saved = AgentSession.newRunning("ram-chat", SessionType.STATUS);
        saved.setId(78L);
        when(sessionRepository.save(any(AgentSession.class))).thenReturn(saved);

        mockMvc.perform(post("/api/ram/chat/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectPaths\":[\"C:/repo\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessionId").value("78"));

        verify(orchestrator, never()).startTurnAsync(anyLong(), anyString(), anyList());
        verify(orchestrator, never()).runTurn(anyLong(), anyString(), anyList());
    }
}
