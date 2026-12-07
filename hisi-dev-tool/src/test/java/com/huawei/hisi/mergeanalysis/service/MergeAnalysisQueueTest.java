package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MergeAnalysisQueue 单测：入队位置语义（把正在执行的那个算在第 1 位）、串行执行（同一时刻只跑一个）、
 * 重跑与完整分析共用队列、单次失败不拖垮队列、重启恢复。
 */
class MergeAnalysisQueueTest {

    private final MergeAnalysisService service = mock(MergeAnalysisService.class);
    private final AgentSessionRepository sessionRepository = mock(AgentSessionRepository.class);
    private final AgentEventRepository eventRepository = mock(AgentEventRepository.class);

    private MergeAnalysisQueue newQueue() {
        MergeAnalysisQueue queue = new MergeAnalysisQueue(service, sessionRepository, eventRepository);
        // 不启动消费线程：位置语义用纯队列测试
        return queue;
    }

    private static void awaitIdle(MergeAnalysisQueue queue) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (queue.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(queue.isRunning(), "队列应回到空闲");
    }

    @Test
    void enqueueReturnsPositionOneBased() {
        MergeAnalysisQueue queue = newQueue();
        assertEquals(1, queue.enqueue(1L, "/p", "src", "dst", null));
        assertEquals(2, queue.enqueue(2L, "/p", "src", "dst", null));
        assertEquals(3, queue.enqueue(3L, "/p", "src", "dst", null));
        assertEquals(1, queue.positionOf(1L));
        assertEquals(2, queue.positionOf(2L));
        assertEquals(3, queue.positionOf(3L));
        assertNull(queue.positionOf(99L));
        assertEquals(3, queue.waitingCount());
    }

    @Test
    void positionCountsInFlightRun() throws Exception {
        MergeAnalysisQueue queue = newQueue();
        CountDownLatch releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS), "第一个会话应被放行");
            return null;
        }).when(service).executeAnalysis(eq(1L), any(), any(), any(), any());

        assertEquals(1, queue.enqueue(1L, "/p", "src", "dst", null));
        queue.start();
        verify(service, timeout(5000)).executeAnalysis(eq(1L), any(), any(), any(), any());

        // 会话 1 正在执行（占第 1 位）：后入队的从 2 起算，不能也拿到 1
        assertEquals(2, queue.enqueue(2L, "/p", "src", "dst", null));
        assertEquals(3, queue.enqueue(3L, "/p", "src", "dst", null));
        assertEquals(1, queue.positionOf(1L));
        assertEquals(2, queue.positionOf(2L));
        assertEquals(3, queue.positionOf(3L));
        assertTrue(queue.isRunning());
        assertEquals(1L, queue.currentSessionId());
        assertEquals(2, queue.waitingCount());

        releaseFirst.countDown();
        verify(service, timeout(5000)).executeAnalysis(eq(3L), any(), any(), any(), any());
        awaitIdle(queue);
        assertEquals(0, queue.waitingCount());
        assertNull(queue.positionOf(3L));
        assertNull(queue.currentSessionId());
        queue.stop();
    }

    @Test
    void consumerRunsSeriallyAndIsolatesFailures() throws Exception {
        MergeAnalysisQueue queue = newQueue();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch thirdDone = new CountDownLatch(1);

        doAnswer(invocation -> {
            if (invocation.getArgument(0, Long.class) == 1L) {
                firstStarted.countDown();
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS), "第一个会话应被放行");
            } else if (invocation.getArgument(0, Long.class) == 3L) {
                thirdDone.countDown();
            }
            return null;
        }).when(service).executeAnalysis(anyLong(), any(), any(), any(), any());
        doThrow(new RuntimeException("boom")).when(service)
                .executeAnalysis(eq(2L), any(), any(), any(), any());

        queue.enqueue(1L, "/p", "src", "dst", null);
        queue.enqueue(2L, "/p", "src", "dst", null);
        queue.enqueue(3L, "/p", "src", "dst", null);
        queue.start();

        // 第一个执行后阻塞：第二个不能开始（串行）
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
        Thread.sleep(200);
        verify(service, never()).executeAnalysis(eq(3L), any(), any(), any(), any());
        releaseFirst.countDown();

        // 第二个失败后队列继续第三个（隔离）——FAILED 标记是 service 内部职责，此处只验证队列不中断
        assertTrue(thirdDone.await(5, TimeUnit.SECONDS), "失败后应继续执行下一个");
        verify(service).executeAnalysis(eq(3L), any(), any(), any(), any());
        queue.stop();
    }

    @Test
    void rerunSharesTheQueueWithFullAnalysis() throws Exception {
        MergeAnalysisQueue queue = newQueue();
        CountDownLatch releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS), "第一个会话应被放行");
            return null;
        }).when(service).executeAnalysis(eq(1L), any(), any(), any(), any());

        assertEquals(1, queue.enqueue(1L, "/p", "src", "dst", null));
        queue.start();
        verify(service, timeout(5000)).executeAnalysis(eq(1L), any(), any(), any(), any());

        // 重跑排在正在执行的完整分析后面：位置 2，且此刻还没开始
        assertEquals(2, queue.enqueueRerun(9L, "impact_analysis"));
        assertEquals(2, queue.positionOf(9L));
        verify(service, never()).rerunFromNode(anyLong(), any());

        releaseFirst.countDown();
        verify(service, timeout(5000)).rerunFromNode(9L, "impact_analysis");
        verify(service, never()).executeAnalysis(eq(9L), any(), any(), any(), any());
        queue.stop();
    }

    @Test
    void recoveryRequeuesRunningSessionsWithoutEvents() {
        MergeAnalysisQueue queue = newQueue();
        AgentSession orphan = AgentSession.builder()
                .userId("merge-analysis").status(SessionStatus.RUNNING)
                .sessionType(SessionType.MERGE_ANALYSIS)
                .projectPaths("/p").sourceBranch("src").targetBranch("dst").build();
        orphan.setId(77L);
        AgentSession started = AgentSession.builder()
                .userId("merge-analysis").status(SessionStatus.RUNNING)
                .sessionType(SessionType.MERGE_ANALYSIS).build();
        started.setId(78L);

        when(sessionRepository.listByStatusesAndSessionType(
                List.of("RUNNING"), "MERGE_ANALYSIS", 500)).thenReturn(List.of(orphan, started));
        when(eventRepository.countBySessionId(77L)).thenReturn(0L);
        when(eventRepository.countBySessionId(78L)).thenReturn(3L);

        queue.recoverPending();

        assertEquals(1, queue.waitingCount());
        assertEquals(1, queue.positionOf(77L));
        assertNull(queue.positionOf(78L));
    }

    @Test
    void recoveryRequeuesPendingRerunOnly() throws Exception {
        MergeAnalysisQueue queue = newQueue();
        // 重跑已登记（最后一条是 NODES_CLEARED）但没等到执行 → 按原节点重新排队
        AgentSession pendingRerun = runningSession(79L, "impact_analysis");
        // 重跑已经开跑（NODES_CLEARED 之后有 NODE_START）→ 执行到一半被重启打断 → 标 FAILED
        AgentSession midRerun = runningSession(80L, "impact_analysis");

        when(sessionRepository.listByStatusesAndSessionType(
                List.of("RUNNING"), "MERGE_ANALYSIS", 500)).thenReturn(List.of(pendingRerun, midRerun));
        when(eventRepository.countBySessionId(79L)).thenReturn(2L);
        when(eventRepository.countBySessionId(80L)).thenReturn(3L);
        when(eventRepository.findBySessionId(79L)).thenReturn(List.of(
                event(79L, EventType.HITL_RES), event(79L, EventType.NODES_CLEARED)));
        when(eventRepository.findBySessionId(80L)).thenReturn(List.of(
                event(80L, EventType.NODES_CLEARED), event(80L, EventType.NODE_START), event(80L, EventType.NODE_COMPLETE)));

        queue.recoverPending();
        assertEquals(1, queue.waitingCount());
        assertEquals(1, queue.positionOf(79L));
        assertNull(queue.positionOf(80L));
        // 打断的标 FAILED，不留永远 RUNNING 的僵尸会话；恢复排队的不动
        verify(sessionRepository).updateStatus(80L, SessionStatus.FAILED);
        verify(sessionRepository, never()).updateStatus(79L, SessionStatus.FAILED);
    }

    private static AgentSession runningSession(long id, String rerunFromNode) {
        AgentSession session = AgentSession.builder()
                .userId("merge-analysis").status(SessionStatus.RUNNING)
                .sessionType(SessionType.MERGE_ANALYSIS).build();
        session.setId(id);
        session.setRerunFromNode(rerunFromNode);
        return session;
    }

    private static AgentEvent event(long sessionId, EventType type) {
        return AgentEvent.builder().sessionId(sessionId).type(type).payload("{}").build();
    }
}
