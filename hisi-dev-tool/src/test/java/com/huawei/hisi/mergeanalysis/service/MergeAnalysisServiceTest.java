package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.workflow.DagExecutor;
import com.huawei.hisi.workflow.ExecutionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 合入分析的结论确认门（终态门，在服务层加）：
 * 分析完整跑完停在 WAITING_CONFIRM，确认后 DONE，驳回必填反馈并从影响面重跑。
 */
@DisplayName("合入分析：结论确认门")
class MergeAnalysisServiceTest {

    private AgentSessionRepository sessionRepository;
    private AgentEventRepository eventRepository;
    private DagExecutor dagExecutor;
    private MergeAnalysisService service;

    @BeforeEach
    void setUp() {
        sessionRepository = mock(AgentSessionRepository.class);
        eventRepository = mock(AgentEventRepository.class);
        dagExecutor = mock(DagExecutor.class);
        MergeAnalysisDagNodes dagNodes = mock(MergeAnalysisDagNodes.class);
        when(dagNodes.nodes()).thenReturn(List.of());
        service = new MergeAnalysisService(sessionRepository, eventRepository, dagExecutor, dagNodes, new ObjectMapper());
    }

    private AgentSession session(long id, SessionStatus status) {
        AgentSession s = AgentSession.builder().userId("merge-analysis").status(status).build();
        s.setId(id);
        return s;
    }

    private ExecutionResult done(long sessionId) {
        return new ExecutionResult(sessionId, SessionStatus.DONE, List.of(), List.of(), Map.of());
    }

    @Test
    @DisplayName("分析跑完后停在 WAITING_CONFIRM 并发出 HITL_REQ")
    void runAnalysisFinishesAtConfirmGate() {
        when(dagExecutor.run(any(), eq(42L), any(), any())).thenReturn(done(42L));

        service.runAnalysis(42L, "/p", "src", "dst", null);

        verify(sessionRepository, timeout(5000)).updateStatus(42L, SessionStatus.WAITING_CONFIRM);
        ArgumentCaptor<AgentEvent> events = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventRepository, timeout(5000).atLeastOnce()).append(events.capture());
        AgentEvent hitlReq = events.getAllValues().stream()
                .filter(e -> e.getType() == EventType.HITL_REQ)
                .findFirst().orElse(null);
        assertNotNull(hitlReq, "终态门应发出 HITL_REQ");
    }

    @Test
    @DisplayName("分析失败不进门：状态保持引擎给出的 FAILED")
    void failedAnalysisSkipsTheGate() {
        when(dagExecutor.run(any(), eq(42L), any(), any()))
                .thenReturn(new ExecutionResult(42L, SessionStatus.FAILED, List.of(), List.of(), Map.of()));

        service.runAnalysis(42L, "/p", "src", "dst", null);

        // 引擎已经置 FAILED；终态门只在 DONE 后触发
        verify(sessionRepository, timeout(2000).times(0)).updateStatus(42L, SessionStatus.WAITING_CONFIRM);
    }

    @Test
    @DisplayName("确认结论：落 HITL_RES(approve) 并置 DONE")
    void confirmApprovesAndMarksDone() {
        // updateStatus 是仓储写，不回头改实例：第二次读取返回 DONE 状态
        when(sessionRepository.findById(42L)).thenReturn(
                Optional.of(session(42L, SessionStatus.WAITING_CONFIRM)),
                Optional.of(session(42L, SessionStatus.DONE)));
        when(eventRepository.findMaxSeq(42L)).thenReturn(9L);

        MergeAnalysisService.ConfirmOutcome outcome = service.confirm(42L, "approve", null);

        assertTrue(outcome.ok());
        assertEquals(SessionStatus.DONE, outcome.status());
        verify(sessionRepository).updateStatus(42L, SessionStatus.DONE);
        ArgumentCaptor<AgentEvent> events = ArgumentCaptor.forClass(AgentEvent.class);
        verify(eventRepository).append(events.capture());
        AgentEvent res = events.getValue();
        assertEquals(EventType.HITL_RES, res.getType());
        assertTrue(res.getPayload().contains("\"action\":\"approve\""));
    }

    @Test
    @DisplayName("驳回必填反馈：带反馈登记从影响面重跑，重跑完再次停下等确认")
    void rejectRequiresFeedbackAndReruns() {
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session(42L, SessionStatus.WAITING_CONFIRM)));
        when(eventRepository.findMaxSeq(42L)).thenReturn(9L);
        when(dagExecutor.run(any(), eq(42L), any(), any())).thenReturn(done(42L));

        // 没有反馈 → 拒绝
        assertFalse(service.confirm(42L, "reject", "  ").ok());

        MergeAnalysisService.ConfirmOutcome outcome = service.confirm(42L, "reject", "漏了管理端的调用入口");

        assertTrue(outcome.ok());
        // 会话被置回 RUNNING 且挂了重跑起点；重跑起点交回调用方送进单飞队列
        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository).update(saved.capture());
        assertEquals(SessionStatus.RUNNING, saved.getValue().getStatus());
        assertEquals("impact_analysis", saved.getValue().getRerunFromNode());
        assertEquals("impact_analysis", outcome.rerunFromNode());
        // 驳回本身不发起执行（执行只经单飞队列，同一时刻只跑一个）
        verify(dagExecutor, never()).run(any(), anyLong(), any(), any());

        // 队列驱动重跑：同步执行，跑完再次进门等确认
        service.rerunFromNode(42L, "impact_analysis");
        verify(sessionRepository).updateStatus(42L, SessionStatus.WAITING_CONFIRM);
    }

    @Test
    @DisplayName("重跑失败：标记 FAILED 后抛出，队列据此继续取下一个")
    void rerunFailureMarksFailedAndRethrows() {
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session(42L, SessionStatus.RUNNING)));
        when(dagExecutor.run(any(), eq(42L), any(), any())).thenThrow(new RuntimeException("boom"));

        assertThrows(RuntimeException.class, () -> service.rerunFromNode(42L, "impact_analysis"));

        verify(sessionRepository).updateStatus(42L, SessionStatus.FAILED);
    }

    @Test
    @DisplayName("不在待确认状态、或未知 action 时拒绝")
    void confirmRefusesInvalidStates() {
        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session(42L, SessionStatus.RUNNING)));
        assertFalse(service.confirm(42L, "approve", null).ok());
        verify(eventRepository, never()).append(any());

        when(sessionRepository.findById(42L)).thenReturn(Optional.of(session(42L, SessionStatus.WAITING_CONFIRM)));
        assertFalse(service.confirm(42L, "maybe", null).ok());
        verify(eventRepository, never()).append(any());

        when(sessionRepository.findById(43L)).thenReturn(Optional.empty());
        assertFalse(service.confirm(43L, "approve", null).ok());
    }
}
