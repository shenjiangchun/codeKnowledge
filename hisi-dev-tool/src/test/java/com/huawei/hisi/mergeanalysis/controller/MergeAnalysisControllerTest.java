package com.huawei.hisi.mergeanalysis.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisQueue;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.service.ReportExportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 合入分析：结论确认门端点 + 单飞队列接线（照 RamController 的 standalone MockMvc 范式）。 */
@DisplayName("合入分析：确认门与单飞队列")
class MergeAnalysisControllerTest {

    private AgentSessionRepository sessionRepository;
    private MergeAnalysisService mergeAnalysisService;
    private MergeAnalysisQueue mergeAnalysisQueue;
    private AgentEventRepository eventRepository;
    private DiffExtractService diffExtractService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        sessionRepository = mock(AgentSessionRepository.class);
        mergeAnalysisService = mock(MergeAnalysisService.class);
        mergeAnalysisQueue = mock(MergeAnalysisQueue.class);
        eventRepository = mock(AgentEventRepository.class);
        diffExtractService = mock(DiffExtractService.class);
        MergeAnalysisController controller = new MergeAnalysisController(
                diffExtractService, mergeAnalysisService, mergeAnalysisQueue,
                sessionRepository,
                eventRepository, new ObjectMapper(), mock(ReportExportService.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private AgentSession waitingSession(long id) {
        AgentSession session = AgentSession.builder().userId("merge-analysis").status(SessionStatus.WAITING_CONFIRM).build();
        session.setId(id);
        return session;
    }

    @Test
    @DisplayName("确认结论：approve 返回 accepted 与 nextSeq，不触发重跑")
    void confirmApproves() throws Exception {
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(waitingSession(42L)));
        when(mergeAnalysisService.confirm(42L, "approve", null))
                .thenReturn(MergeAnalysisService.ConfirmOutcome.ok(SessionStatus.DONE, 9L));

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.nextSeq").value(9));
        verify(mergeAnalysisService).confirm(42L, "approve", null);
        verify(mergeAnalysisQueue, never()).enqueueRerun(anyLong(), any());
    }

    @Test
    @DisplayName("驳回：重跑送进单飞队列，不在请求线程里直接执行")
    void confirmRejectEnqueuesRerun() throws Exception {
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(waitingSession(42L)));
        when(mergeAnalysisService.confirm(42L, "reject", "漏了管理端的调用入口"))
                .thenReturn(MergeAnalysisService.ConfirmOutcome.queued(SessionStatus.RUNNING, 9L, "impact_analysis"));

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"reject\",\"feedback\":\"漏了管理端的调用入口\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(true));
        verify(mergeAnalysisQueue).enqueueRerun(42L, "impact_analysis");
    }

    @Test
    @DisplayName("驳回缺反馈：400 且不登记重跑")
    void confirmRejectWithoutFeedback() throws Exception {
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(waitingSession(42L)));
        when(mergeAnalysisService.confirm(42L, "reject", "  "))
                .thenReturn(MergeAnalysisService.ConfirmOutcome.error("驳回必须填写反馈"));

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"reject\",\"feedback\":\"  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
        verify(mergeAnalysisQueue, never()).enqueueRerun(anyLong(), any());
    }

    @Test
    @DisplayName("会话不存在：404")
    void confirmUnknownSession() throws Exception {
        when(sessionRepository.findByUuid("nope")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/merge-analysis/sessions/nope/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    @DisplayName("重跑：入单飞队列并返回排队位置")
    void rerunFromNodeEnqueues() throws Exception {
        AgentSession session = waitingSession(42L);
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(session));
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));
        when(mergeAnalysisQueue.positionOf(42L)).thenReturn(null);
        when(eventRepository.findMaxSeq(42L)).thenReturn(7L);
        when(mergeAnalysisQueue.enqueueRerun(42L, "impact_analysis")).thenReturn(3);

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/rerun-from/impact_analysis"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dispatched").value(true))
                .andExpect(jsonPath("$.data.nextSeq").value(7))
                .andExpect(jsonPath("$.data.queuePosition").value(3));
        verify(mergeAnalysisQueue).enqueueRerun(42L, "impact_analysis");
    }

    @Test
    @DisplayName("重跑：会话仍在队列/执行中时拒绝（409），不重复入队")
    void rerunRefusesQueuedSession() throws Exception {
        AgentSession session = waitingSession(42L);
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(session));
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session));
        when(mergeAnalysisQueue.positionOf(42L)).thenReturn(2);

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/rerun-from/impact_analysis"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409));
        verify(mergeAnalysisQueue, never()).enqueueRerun(anyLong(), any());
    }

    @Test
    @DisplayName("队列状态：执行态取自队列自身，当前会话句柄按 id 回查一次")
    void queueStatusComesFromQueue() throws Exception {
        AgentSession running = AgentSession.builder().userId("merge-analysis").status(SessionStatus.RUNNING).build();
        running.setId(42L);
        running.setUuid("h1");
        when(mergeAnalysisQueue.currentSessionId()).thenReturn(42L);
        when(mergeAnalysisQueue.waitingCount()).thenReturn(2);
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(running));

        mockMvc.perform(get("/api/merge-analysis/queue"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.running").value(true))
                .andExpect(jsonPath("$.data.waiting").value(2))
                .andExpect(jsonPath("$.data.currentSessionId").value("h1"));
    }

    @Test
    @DisplayName("队列状态：空闲时不查库")
    void queueStatusIdleDoesNotTouchDb() throws Exception {
        when(mergeAnalysisQueue.currentSessionId()).thenReturn(null);

        mockMvc.perform(get("/api/merge-analysis/queue"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.running").value(false))
                .andExpect(jsonPath("$.data.waiting").value(0))
                .andExpect(jsonPath("$.data.currentSessionId").doesNotExist());
        verifyNoInteractions(sessionRepository);
    }

    @Test
    @DisplayName("分支列表：非法仓库路径返回 400 而不是 500（探索发现原为未捕获 RuntimeException → 500）")
    void branchesInvalidRepoReturns400() throws Exception {
        when(diffExtractService.listBranches("/not-a-repo"))
                .thenThrow(new RuntimeException("Failed to list branches: repository not found"));

        mockMvc.perform(get("/api/merge-analysis/branches").param("projectPath", "/not-a-repo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("diff 提取：非法仓库路径返回 400 而不是 500")
    void diffInvalidRepoReturns400() throws Exception {
        when(diffExtractService.extractDiff("/not-a-repo", "a", "b"))
                .thenThrow(new RuntimeException("Failed to extract diff: repository not found"));

        mockMvc.perform(post("/api/merge-analysis/diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectPath\":\"/not-a-repo\",\"sourceBranch\":\"a\",\"targetBranch\":\"b\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("冲突预检（F3）：只调探测服务，原样返回结论")
    void conflictPrecheckReturnsTheVerdict() throws Exception {
        when(diffExtractService.detectMergeConflict("/repo", "feature", "master"))
                .thenReturn(DiffResult.MergeConflict.none("无冲突", "abc12345", false, 2, 1, 0));

        mockMvc.perform(get("/api/merge-analysis/conflict")
                        .param("projectPath", "/repo").param("sourceBranch", "feature").param("targetBranch", "master"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NONE"))
                .andExpect(jsonPath("$.data.mergeBase").value("abc12345"))
                .andExpect(jsonPath("$.data.summary").value("无冲突"));
        verify(diffExtractService).detectMergeConflict("/repo", "feature", "master");
    }
}
