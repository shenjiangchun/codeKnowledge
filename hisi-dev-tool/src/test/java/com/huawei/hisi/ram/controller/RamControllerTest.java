package com.huawei.hisi.ram.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.mcp.McpResponse;
import com.huawei.hisi.ram.mcp.RamMcpServer;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.nodes.TechPlanNode;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.SessionMappingService;
import com.huawei.hisi.service.ReportExportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("RamController REST endpoints")
class RamControllerTest {

    @Mock
    private RamMcpServer ramMcpServer;
    @Mock
    private AgentEventRepository eventRepository;
    @Mock
    private AgentSessionRepository sessionRepository;
    @Mock
    private TechPlanNode techPlanNode;
    @Mock
    private SessionMappingService sessionMappingService;
    @Mock
    private ReportExportService reportExportService;

    private ObjectMapper objectMapper;
    private RamController controller;
    private MockMvc mockMvc;
    private ScheduledExecutorService scheduler;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        // Synchronous executor so the async call observed within the test thread.
        Executor sameThread = Runnable::run;
        scheduler = Executors.newSingleThreadScheduledExecutor();
        controller = new RamController(ramMcpServer, eventRepository, sessionRepository,
                objectMapper, techPlanNode, sessionMappingService, reportExportService,
                sameThread, scheduler);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("POST /sessions returns a UUID handle and triggers analyze_requirement")
    void startSession_dispatchesAnalyze() throws Exception {
        // Pre-create returns a session row with a long id so the controller can
        // register the UUID->id mapping synchronously, BEFORE the async dispatch.
        AgentSession seeded = AgentSession.builder().id(42L).userId("alice")
                .status(SessionStatus.RUNNING).build();
        when(sessionRepository.save(any(AgentSession.class))).thenReturn(seeded);
        when(ramMcpServer.invoke(eq("analyze_requirement"), anyMap()))
                .thenReturn(McpResponse.ok(Map.of("session_id", 42L, "status", "DONE")));

        String body = "{\"rawInput\":\"add login\",\"projectPath\":\"/tmp/proj\",\"userId\":\"alice\"}";
        var result = mockMvc.perform(post("/api/ram/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.sessionId").exists())
                .andReturn();

        // Async dispatch should have called analyze_requirement with the pre-allocated id.
        ArgumentCaptor<Map<String, Object>> argsCap = ArgumentCaptor.forClass(Map.class);
        verify(ramMcpServer, timeout(2000).times(1))
                .invoke(eq("analyze_requirement"), argsCap.capture());
        assertThat(argsCap.getValue())
                .containsEntry("raw_input", "add login")
                .containsEntry("user_id", "alice")
                .containsEntry("mode", "interactive")
                .containsEntry("project_path", "/tmp/proj")
                .containsEntry("session_id", 42L);

        String json = result.getResponse().getContentAsString();
        assertThat(json).contains("sessionId");
    }

    @Test
    @DisplayName("POST /sessions/{sid}/clarify forwards answers and reports nextSeq")
    void clarify_delegatesToServer() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(7L);
        when(ramMcpServer.invoke(eq("submit_clarification"), anyMap()))
                .thenReturn(McpResponse.ok(Map.of("session_id", 7L, "status", "DONE")));
        when(eventRepository.findMaxSeq(7L)).thenReturn(11L);

        String body = "{\"answers\":{\"q1\":\"yes\"}}";
        mockMvc.perform(post("/api/ram/sessions/" + handle + "/clarify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.nextSeq").value(11));

        ArgumentCaptor<Map<String, Object>> argsCap = ArgumentCaptor.forClass(Map.class);
        verify(ramMcpServer).invoke(eq("submit_clarification"), argsCap.capture());
        assertThat(argsCap.getValue()).containsEntry("session_id", 7L);
        assertThat(argsCap.getValue().get("answers")).isInstanceOf(Map.class);
    }

    @Test
    @DisplayName("POST /sessions/{sid}/resume returns resumed=true")
    void resume_delegatesToServer() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(9L);
        when(ramMcpServer.invoke(eq("resume_session"), anyMap()))
                .thenReturn(McpResponse.ok(Map.of("session_id", 9L, "status", "DONE")));

        mockMvc.perform(post("/api/ram/sessions/" + handle + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resumed").value(true));

        verify(ramMcpServer).invoke(eq("resume_session"), anyMap());
    }

    @Test
    @DisplayName("POST /sessions/{sid}/abort appends ERROR event and marks session ABORTED")
    void abort_marksSessionAborted() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(5L);
        AgentEvent appended = AgentEvent.builder()
                .id(1L).sessionId(5L).seq(1L).type(EventType.ERROR)
                .idempotencyKey("abort-5-1").createdAt(0L).build();
        when(eventRepository.append(any(AgentEvent.class))).thenReturn(appended);

        mockMvc.perform(post("/api/ram/sessions/" + handle + "/abort"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.aborted").value(true));

        ArgumentCaptor<AgentEvent> evCap = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventRepository).append(evCap.capture());
        assertThat(evCap.getValue().getType()).isEqualTo(EventType.ERROR);
        assertThat(evCap.getValue().getPayload()).contains("RUN_ABORTED");
        verify(sessionRepository).updateStatus(5L, SessionStatus.ABORTED);
    }

    @Test
    @DisplayName("POST /sessions/{unknown}/clarify returns 200 with error envelope when handle missing")
    void clarify_unknownHandle_returnsErrorEnvelope() throws Exception {
        // Explicitly configure mock to return null for unknown handle
        when(sessionMappingService.resolveBackendId("missing-handle")).thenReturn(null);

        mockMvc.perform(post("/api/ram/sessions/missing-handle/clarify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answers\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("session not found")));
    }

    @Test
    @DisplayName("GET /sessions/{sid} returns rejoin info with status, currentSeq, clarifyPending")
    void sessionInfo_returnsRejoinInfo() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(21L);
        AgentSession session = AgentSession.builder().id(21L)
                .status(SessionStatus.RUNNING).build();
        when(sessionRepository.findById(21L)).thenReturn(Optional.of(session));
        when(eventRepository.findMaxSeq(21L)).thenReturn(7L);
        AgentEvent clarifyReq = AgentEvent.builder().id(1L).sessionId(21L).seq(7L)
                .type(EventType.CLARIFY_REQ).payload("{}").build();
        when(eventRepository.findBySessionId(21L)).thenReturn(List.of(clarifyReq));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/ram/sessions/" + handle))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.currentSeq").value(7))
                .andExpect(jsonPath("$.data.clarifyPending").value(true));
    }

    @Test
    @DisplayName("GET /sessions/{sid}/stream emits stored events live via SseEmitter")
    void stream_emitsStoredEventsLive() throws Exception {
        String handle = UUID.randomUUID().toString();
        long sid = 88L;
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(sid);

        AgentEvent ev1 = AgentEvent.builder().id(1L).sessionId(sid).seq(1L)
                .type(EventType.ASSISTANT_DELTA).payload("{\"text\":\"hello\"}").build();
        AgentEvent ev2 = AgentEvent.builder().id(2L).sessionId(sid).seq(2L)
                .type(EventType.CHECKPOINT).payload("{\"nodeName\":\"clarify\"}").build();
        when(eventRepository.findBySessionId(sid)).thenReturn(List.of(ev1, ev2));
        when(sessionRepository.findById(sid)).thenReturn(Optional.of(
                AgentSession.builder().id(sid).status(SessionStatus.DONE).build()));

        controller.stream(handle, null, mock(jakarta.servlet.http.HttpServletResponse.class));

        // Wait for the SSE poll loop to read from the repository at least once,
        // which proves the live-poll path runs (not a one-shot post-completion drain).
        verify(eventRepository, timeout(3000).atLeast(1)).findBySessionId(sid);
        verify(sessionRepository, timeout(3000).atLeast(1)).findById(sid);
    }

    // ========== Export Endpoint Tests ==========

    @Test
    @DisplayName("GET /sessions/{sid}/export/md returns 404 when session not found")
    void exportSessionAsMd_notFound_returns404() throws Exception {
        // Arrange
        String unknownHandle = "unknown-handle-for-export";
        when(sessionMappingService.resolveBackendId(unknownHandle)).thenReturn(null);

        // Act & Assert
        mockMvc.perform(get("/api/ram/sessions/" + unknownHandle + "/export/md"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /sessions/{sid}/export/md returns 404 when the session row is missing")
    void exportSessionAsMd_sessionNotFoundInDb_returns404() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(42L);
        when(sessionRepository.findById(42L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/ram/sessions/" + handle + "/export/md"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /sessions/{sid}/export/md 把各节点的结果渲染成可读章节，发起人取会话上的用户")
    void exportSessionAsMd_rendersReadableSections() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(42L);
        AgentSession session = AgentSession.builder().id(42L).uuid(handle)
                .userId("zhangsan").status(SessionStatus.WAITING_HITL).currentNode("clarify").build();
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));
        when(eventRepository.findBySessionId(42L)).thenReturn(List.of(
                checkpoint("clarify", "{\"intent\":\"加 riskLevel 过滤\",\"acceptance_criteria\":[\"列表支持 riskLevel 过滤\"]}"),
                checkpoint("impact", "{\"methods_to_modify\":[{\"className\":\"com.x.SkillService\",\"methodName\":\"list\",\"reason\":\"补过滤条件\"}]}"),
                checkpoint("implement", "{\"biz_plan\":{\"steps\":[\"修改 SkillService#list\"],\"data_flow\":\"x\"},\"api_changes\":[]}"),
                checkpoint("verify", "{\"checks\":[{\"name\":\"acceptance_criteria_addressed\",\"passed\":false,\"detail\":\"d\"}],\"pass\":false,\"blockers\":[\"AC not addressed: 列表支持 riskLevel 过滤\"]}"),
                AgentEvent.builder().sessionId(42L).seq(5L).type(EventType.HITL_REQ)
                        .payload("{\"nodeName\":\"verify\",\"kind\":\"verify_rework\",\"title\":\"校验未通过，需要返工\",\"blockers\":[\"AC not addressed: 列表支持 riskLevel 过滤\"],\"attempt\":2}")
                        .build()));

        var result = mockMvc.perform(get("/api/ram/sessions/" + handle + "/export/md"))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getContentType()).contains("text/markdown");
        String md = new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(md)
                .startsWith("# 需求分析报告")
                .contains("| 发起人 | zhangsan |")
                .contains("| 当前节点 | 校验（verify） |")
                .contains("SkillService#list")
                .contains("**结论：未通过**")
                .contains("AC not addressed: 列表支持 riskLevel 过滤");
        // 结果区不再是事件的原始 JSON
        assertThat(md).doesNotContain("inputsHash").doesNotContain("{\"intent\"");
        verify(reportExportService, never()).exportRamSessionAsMd(anyString());
    }

    private static AgentEvent checkpoint(String node, String outputJson) {
        return AgentEvent.builder().sessionId(42L).seq(1L).type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"" + node + "\",\"inputsHash\":\"h\",\"output\":" + outputJson + "}")
                .build();
    }

    @Test
    @DisplayName("GET /sessions/{sid} 带上推断出的当前节点与人工门摘要（校验门有标题、阻塞项、第几次）")
    void sessionInfo_returnsCurrentNodeAndVerifyGate() throws Exception {
        String handle = UUID.randomUUID().toString();
        when(sessionMappingService.resolveBackendId(handle)).thenReturn(21L);
        when(sessionRepository.findById(21L)).thenReturn(Optional.of(AgentSession.builder().id(21L)
                .status(SessionStatus.WAITING_HITL).currentNode("clarify").build()));
        when(eventRepository.findMaxSeq(21L)).thenReturn(9L);
        when(eventRepository.findBySessionId(21L)).thenReturn(List.of(
                checkpoint("verify", "{\"pass\":false}"),
                AgentEvent.builder().sessionId(21L).seq(9L).type(EventType.HITL_REQ)
                        .payload("{\"nodeName\":\"verify\",\"kind\":\"verify_rework\",\"title\":\"校验未通过，需要返工\","
                                + "\"blockers\":[\"AC not addressed: x\"],\"attempt\":2,\"autoReworkDone\":true,\"output\":{\"pass\":false}}")
                        .build()));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/ram/sessions/" + handle))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WAITING_HITL"))
                .andExpect(jsonPath("$.data.hitlPending").value(true))
                .andExpect(jsonPath("$.data.hitlNodeName").value("verify"))
                .andExpect(jsonPath("$.data.currentNode").value("verify"))
                .andExpect(jsonPath("$.data.hitlGate.kind").value("verify_rework"))
                .andExpect(jsonPath("$.data.hitlGate.title").value("校验未通过，需要返工"))
                .andExpect(jsonPath("$.data.hitlGate.blockers[0]").value("AC not addressed: x"))
                .andExpect(jsonPath("$.data.hitlGate.attempt").value(2))
                .andExpect(jsonPath("$.data.hitlGate.output").doesNotExist());
    }

    @Test
    @DisplayName("POST /sessions 的发起人取登录态里的用户名（前端不传 userId），其次才是请求体")
    void startSession_recordsTheRealInitiator() throws Exception {
        when(sessionRepository.save(any(AgentSession.class))).thenReturn(
                AgentSession.builder().id(43L).build());
        when(ramMcpServer.invoke(eq("analyze_requirement"), anyMap()))
                .thenReturn(McpResponse.ok(Map.of("session_id", 43L, "status", "DONE")));

        // 登录态是 zhangsan、请求体不带 userId
        mockMvc.perform(post("/api/ram/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rawInput\":\"add login\"}")
                        .requestAttr(com.huawei.hisi.config.SecurityContext.ATTR_NAME,
                                new com.huawei.hisi.config.SecurityContext("zhangsan", "USER")))
                .andExpect(status().isOk());
        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository, atLeast(1)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getUserId()).isEqualTo("zhangsan");

        // 没有登录态时才退到请求体里的 userId
        assertThat(RamController.initiatorOf("bob", null)).isEqualTo("bob");
        assertThat(RamController.initiatorOf(null, null)).isEqualTo("anonymous");
    }

}
