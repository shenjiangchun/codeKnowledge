package com.huawei.hisi.mergeanalysis.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisService;
import com.huawei.hisi.model.ApiResponse;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 合入分析确认门端点（照 RamController 的 standalone MockMvc 范式）。 */
@DisplayName("合入分析：结论确认门端点")
class MergeAnalysisControllerTest {

    private AgentSessionRepository sessionRepository;
    private MergeAnalysisService mergeAnalysisService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        sessionRepository = mock(AgentSessionRepository.class);
        mergeAnalysisService = mock(MergeAnalysisService.class);
        MergeAnalysisController controller = new MergeAnalysisController(
                mock(DiffExtractService.class), mergeAnalysisService, sessionRepository,
                mock(AgentEventRepository.class), new ObjectMapper(), mock(ReportExportService.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("确认结论：approve 返回 accepted 与 nextSeq")
    void confirmApproves() throws Exception {
        AgentSession session = AgentSession.builder().userId("merge-analysis").status(SessionStatus.WAITING_CONFIRM).build();
        session.setId(42L);
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(session));
        when(mergeAnalysisService.confirm(42L, "approve", null))
                .thenReturn(new MergeAnalysisService.ConfirmOutcome(true, null, SessionStatus.DONE, 9L));

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.nextSeq").value(9));
        verify(mergeAnalysisService).confirm(42L, "approve", null);
    }

    @Test
    @DisplayName("驳回缺反馈：400 并透出错误")
    void confirmRejectWithoutFeedback() throws Exception {
        AgentSession session = AgentSession.builder().userId("merge-analysis").status(SessionStatus.WAITING_CONFIRM).build();
        session.setId(42L);
        when(sessionRepository.findByUuid("h1")).thenReturn(Optional.of(session));
        when(mergeAnalysisService.confirm(42L, "reject", "  "))
                .thenReturn(MergeAnalysisService.ConfirmOutcome.error("驳回必须填写反馈"));

        mockMvc.perform(post("/api/merge-analysis/sessions/h1/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"reject\",\"feedback\":\"  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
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
}
