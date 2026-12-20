package com.huawei.hisi.workbench.service;

import com.huawei.hisi.agentflow.AgentFlowCancelRegistry;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.SessionMappingService;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FixRunServiceTest {

    private WorkbenchRepository workbenchRepository;
    private WorkbenchFixRunRepository runRepository;
    private AgentSessionRepository sessionRepository;
    private FixRunRunner runner;
    private WorkbenchEventSink events;
    private WorkbenchStatusMirror statusMirror;
    private FixRunService service;

    @BeforeEach
    void setUp() {
        workbenchRepository = mock(WorkbenchRepository.class);
        runRepository = mock(WorkbenchFixRunRepository.class);
        sessionRepository = mock(AgentSessionRepository.class);
        runner = mock(FixRunRunner.class);
        events = mock(WorkbenchEventSink.class);
        statusMirror = mock(WorkbenchStatusMirror.class);
        service = new FixRunService(workbenchRepository, runRepository, sessionRepository,
                mock(SessionMappingService.class), new AgentFlowCancelRegistry(), runner, events,
                statusMirror, 2, true);
    }

    private WorkbenchItem item(String key, String status) {
        return WorkbenchItem.builder().id(11L).itemKey(key).projectPath("P1").title("t").severity("P0")
                .status(status).build();
    }

    private void stubSessionSave() {
        when(sessionRepository.save(any(AgentSession.class))).thenAnswer(inv -> {
            AgentSession session = inv.getArgument(0);
            session.setId(42L);
            return session;
        });
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> {
            WorkbenchFixRun run = inv.getArgument(0);
            if (run.getId() == null) {
                run.setId(7L);
            }
            return run;
        });
    }

    @Test
    void startCreatesSessionRunAndDispatches() {
        stubSessionSave();
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_NEW));
        when(runRepository.findActiveByItemKey("k1")).thenReturn(Optional.empty());
        when(runRepository.countExecuting()).thenReturn(0L);

        FixRunService.StartResult result = service.start("k1", true);

        assertTrue(result.ok());
        assertEquals(7L, result.run().getId());
        assertEquals("k1", result.run().getItemKey());
        assertEquals(WorkbenchFixRun.STATUS_RUNNING, result.run().getStatus());
        assertTrue(result.run().isPushRequested());
        verify(runner).submit(any(WorkbenchFixRun.class));
        // 状态必须走专门的状态更新（upsertItem 的冲突分支不写 status）
        verify(workbenchRepository).updateStatus(11L, WorkbenchItem.STATUS_RUNNING, 7L);
    }

    @Test
    void startRefusesUnknownItemAndActiveRun() {
        when(workbenchRepository.findByKey("nope")).thenReturn(null);
        assertFalse(service.start("nope", false).ok());

        stubSessionSave();
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_NEW));
        when(runRepository.findActiveByItemKey("k1")).thenReturn(Optional.of(WorkbenchFixRun.builder().id(1L).build()));
        assertFalse(service.start("k1", false).ok());
        verify(runner, never()).submit(any());
    }

    @Test
    void startQueuesWhenSlotsFull() {
        stubSessionSave();
        when(workbenchRepository.findByKey("k2")).thenReturn(item("k2", WorkbenchItem.STATUS_NEW));
        when(runRepository.findActiveByItemKey("k2")).thenReturn(Optional.empty());
        when(runRepository.countExecuting()).thenReturn(2L);

        FixRunService.StartResult result = service.start("k2", false);

        assertTrue(result.ok());
        assertEquals(WorkbenchFixRun.STATUS_QUEUED, result.run().getStatus());
        verify(runner, never()).submit(any());
        // 待办保持待处理，运行 id 挂在行上供跳转
        verify(workbenchRepository).updateStatus(11L, WorkbenchItem.STATUS_NEW, 7L);
    }

    @Test
    void startRefusesClosedItemsUntilTheyAreRestored() {
        when(workbenchRepository.findByKey("done")).thenReturn(item("done", WorkbenchItem.STATUS_DONE));
        when(workbenchRepository.findByKey("ignored")).thenReturn(item("ignored", WorkbenchItem.STATUS_IGNORED));
        when(workbenchRepository.findByKey("gone")).thenReturn(item("gone", WorkbenchItem.STATUS_VANISHED));

        // 已完成 / 已忽略（含证据阶段判不成立的）/ 已消失：都要先恢复为待处理才能再发起修复
        FixRunService.StartResult done = service.start("done", false);
        FixRunService.StartResult ignored = service.start("ignored", false);
        FixRunService.StartResult gone = service.start("gone", false);

        assertFalse(done.ok());
        assertTrue(done.error().contains("先恢复"), done.error());
        assertFalse(ignored.ok());
        assertTrue(ignored.error().contains("已忽略"), ignored.error());
        assertFalse(gone.ok());
        assertTrue(gone.error().contains("已消失"), gone.error());
        verify(runner, never()).submit(any());
        verify(runRepository, never()).save(any());
    }

    @Test
    void drainDropsAQueuedRunWhoseItemWasClosedWhileItWaited() {
        // 排队期间最新一轮分析里已经没有这条待办（同步把它转成了已消失）：这次修复没有对象了
        WorkbenchFixRun gone = WorkbenchFixRun.builder().id(3L).itemKey("gone").sessionId(42L)
                .status(WorkbenchFixRun.STATUS_QUEUED).build();
        WorkbenchFixRun next = WorkbenchFixRun.builder().id(4L).itemKey("k4")
                .status(WorkbenchFixRun.STATUS_QUEUED).build();
        when(runRepository.findOldestQueued()).thenReturn(Optional.of(gone), Optional.of(next), Optional.empty());
        when(runRepository.countExecuting()).thenReturn(1L, 1L, 2L);
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("gone")).thenReturn(item("gone", WorkbenchItem.STATUS_VANISHED));
        when(workbenchRepository.findByKey("k4")).thenReturn(item("k4", WorkbenchItem.STATUS_NEW));

        service.drain();

        assertEquals(WorkbenchFixRun.STATUS_ABORTED, gone.getStatus());
        assertTrue(gone.getErrorMessage().contains("排队期间待办已关闭"), gone.getErrorMessage());
        // 待办的「已消失」不能被排水改回修复中
        verify(workbenchRepository, never()).updateStatus(anyLong(), anyString(), org.mockito.ArgumentMatchers.eq(3L));
        verify(sessionRepository).updateStatus(42L, com.huawei.hisi.ram.model.SessionStatus.ABORTED);
        verify(runner, never()).submit(gone);
        // 后面排队的那条照常补位
        assertEquals(WorkbenchFixRun.STATUS_RUNNING, next.getStatus());
        verify(runner).submit(next);
    }

    @Test
    void drainPromotesOldestQueuedWhenSlotFrees() {
        WorkbenchFixRun queued = WorkbenchFixRun.builder().id(3L).itemKey("k3").status(WorkbenchFixRun.STATUS_QUEUED).build();
        when(runRepository.findOldestQueued()).thenReturn(Optional.of(queued));
        when(runRepository.countExecuting()).thenReturn(1L, 2L);
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("k3")).thenReturn(item("k3", WorkbenchItem.STATUS_NEW));

        service.drain();

        assertEquals(WorkbenchFixRun.STATUS_RUNNING, queued.getStatus());
        verify(runner).submit(queued);
        verify(workbenchRepository).updateStatus(11L, WorkbenchItem.STATUS_RUNNING, 3L);
    }

    @Test
    void confirmAdvancesPastProposalAndResubmits() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).itemKey("k1").status(WorkbenchFixRun.STATUS_WAITING_CONFIRM).stageIndex(1).build()));
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_WAITING));

        FixRunService.ConfirmOutcome outcome = service.confirm(7L, "B", true);

        assertTrue(outcome.ok());
        assertEquals("B", outcome.run().getChosenOption());
        assertTrue(outcome.run().isPushRequested());
        // 确认即跳过方案阶段：重新提交的执行循环从 Spec 起步，不会把方案再生成一遍
        assertEquals(2, outcome.run().getStageIndex());
        verify(runner).submit(any(WorkbenchFixRun.class));
    }

    @Test
    void confirmRefusesWhenNotWaiting() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).status(WorkbenchFixRun.STATUS_RUNNING).build()));

        FixRunService.ConfirmOutcome outcome = service.confirm(7L, "B", false);

        assertFalse(outcome.ok());
        verify(runner, never()).submit(any());
    }

    @Test
    void rejectPersistsFeedbackForTheProposalRerun() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).itemKey("k1").sessionId(42L).status(WorkbenchFixRun.STATUS_WAITING_CONFIRM).build()));
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_WAITING));

        assertTrue(service.reject(7L, "考虑更小的改动").ok());
        // 反馈落成事件，重新提交后由执行循环读回方案生成提示词
        verify(events).rejectFeedback(42L, "考虑更小的改动");
        verify(runner).submit(any(WorkbenchFixRun.class));
    }

    @Test
    void abortSignalsCancelAndKillsProcesses() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).status(WorkbenchFixRun.STATUS_RUNNING).build()));

        assertTrue(service.abort(7L));

        verify(runner).killProcesses(7L);
    }

    @Test
    void abortQueuedRunMarksAbortedDirectly() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).itemKey("k1").sessionId(42L).status(WorkbenchFixRun.STATUS_QUEUED).build()));
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_NEW));

        assertTrue(service.abort(7L));

        ArgumentCaptor<WorkbenchFixRun> saved = ArgumentCaptor.forClass(WorkbenchFixRun.class);
        verify(runRepository).save(saved.capture());
        assertEquals(WorkbenchFixRun.STATUS_ABORTED, saved.getValue().getStatus());
        verify(runner, never()).killProcesses(7L);
        verify(workbenchRepository).updateStatus(11L, WorkbenchItem.STATUS_NEW, 7L);
        verify(sessionRepository).updateStatus(42L, com.huawei.hisi.ram.model.SessionStatus.ABORTED);
    }

    @Test
    void abortRefusesFinishedRuns() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).status(WorkbenchFixRun.STATUS_DONE).build()));
        assertFalse(service.abort(7L));
        verify(runner, never()).killProcesses(7L);
    }

    @Test
    void resumeContinuesInterruptedRun() {
        when(runRepository.findById(7L)).thenReturn(Optional.of(
                WorkbenchFixRun.builder().id(7L).itemKey("k1").status(WorkbenchFixRun.STATUS_INTERRUPTED).stageIndex(4).build()));
        when(runRepository.save(any(WorkbenchFixRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workbenchRepository.findByKey("k1")).thenReturn(item("k1", WorkbenchItem.STATUS_FAILED));

        FixRunService.ConfirmOutcome outcome = service.resume(7L);

        assertTrue(outcome.ok());
        assertEquals(WorkbenchFixRun.STATUS_RUNNING, outcome.run().getStatus());
        assertNull(outcome.run().getErrorMessage());
        verify(runner).submit(any(WorkbenchFixRun.class));
    }

    @Test
    void resumeIsRefusedOnceTheWorktreeHasBeenRecycled() {
        // 终态满保留期后工作区被 FixWorktreeJanitor 回收（分支保留）：没有现场可以原地继续，要说清楚而不是报「阶段异常」
        when(runRepository.findById(7L)).thenReturn(Optional.of(WorkbenchFixRun.builder().id(7L).itemKey("k1")
                .status(WorkbenchFixRun.STATUS_FAILED).stageIndex(4)
                .worktreePath(java.nio.file.Path.of("does-not-exist", "fix", "wb-r7-abc").toString())
                .branchName("fix/wb-r7-abc").build()));

        FixRunService.ConfirmOutcome outcome = service.resume(7L);

        assertFalse(outcome.ok());
        assertTrue(outcome.error().contains("工作区已回收"), outcome.error());
        assertTrue(outcome.error().contains("fix/wb-r7-abc"), outcome.error());
        verify(runner, never()).submit(any());
    }

    @Test
    void restartRecoveryInterruptsRunningButKeepsWaitingAndQueued() {
        WorkbenchFixRun running = WorkbenchFixRun.builder().id(1L).status(WorkbenchFixRun.STATUS_RUNNING).build();
        WorkbenchFixRun waiting = WorkbenchFixRun.builder().id(2L).status(WorkbenchFixRun.STATUS_WAITING_CONFIRM).build();
        WorkbenchFixRun queued = WorkbenchFixRun.builder().id(3L).status(WorkbenchFixRun.STATUS_QUEUED).build();
        when(runRepository.listActive()).thenReturn(List.of(running, waiting, queued));

        service.recoverAfterRestart();

        assertEquals(WorkbenchFixRun.STATUS_INTERRUPTED, running.getStatus());
        assertEquals(WorkbenchFixRun.STATUS_WAITING_CONFIRM, waiting.getStatus());
        assertEquals(WorkbenchFixRun.STATUS_QUEUED, queued.getStatus());
        verify(runRepository).save(running);
        verify(runRepository, never()).save(waiting);
        verify(runRepository, never()).save(queued);
    }

    private WorkbenchFixRun failedRun(long id, String itemKey, String error) {
        return WorkbenchFixRun.builder().id(id).itemKey(itemKey).sessionId(100L + id)
                .status(WorkbenchFixRun.STATUS_FAILED).errorMessage(error).build();
    }

    @Test
    void restartTurnsLegacyInvalidFailuresIntoIgnoredItems() {
        // 拍板 B 之前判不成立的运行按失败收尾：同一待办试了两次都失败，当前运行是后一次
        WorkbenchFixRun first = failedRun(15L, "arch:rule:p:a", "待办不成立：第一次的理由");
        WorkbenchFixRun latest = failedRun(16L, "arch:rule:p:a", "待办不成立：第二次的理由");
        WorkbenchFixRun realFailure = failedRun(18L, "arch:rule:p:b", "E2E 未通过：期望 200，实际 201");
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_FAILED)).thenReturn(List.of(first, latest, realFailure));
        when(workbenchRepository.findByKey("arch:rule:p:a")).thenReturn(WorkbenchItem.builder().id(45605L)
                .itemKey("arch:rule:p:a").status(WorkbenchItem.STATUS_FAILED).currentRunId(16L).build());

        service.recoverAfterRestart();

        assertEquals(WorkbenchFixRun.STATUS_INVALID, first.getStatus());
        assertEquals(WorkbenchFixRun.STATUS_INVALID, latest.getStatus());
        verify(runRepository).save(first);
        verify(runRepository).save(latest);
        // 真正的失败（E2E 没过）不是待办不成立，不动
        assertEquals(WorkbenchFixRun.STATUS_FAILED, realFailure.getStatus());
        verify(runRepository, never()).save(realFailure);
        // 会话不再按失败挂着
        verify(sessionRepository).updateStatus(115L, SessionStatus.DONE);
        verify(sessionRepository).updateStatus(116L, SessionStatus.DONE);
        // 待办改为已忽略：理由取当前运行（后一次）的结论，并回写源 issue
        verify(workbenchRepository).updateStatus(45605L, WorkbenchItem.STATUS_IGNORED, 16L, "待办不成立：第二次的理由");
        verify(statusMirror).onItemStatusChanged("arch:rule:p:a", WorkbenchItem.STATUS_IGNORED,
                "待办不成立，已自动忽略并关单：待办不成立：第二次的理由");
    }

    @Test
    void restartLeavesItemsThatMovedOnAfterTheLegacyFailureAlone() {
        // 这条待办后来被新一轮快照判为已消失：只改运行和会话，待办保持已消失
        WorkbenchFixRun vanished = failedRun(17L, "arch:rule:p:c", "待办不成立：不是死代码");
        // 这条待办之后又发起过一次（当前运行已是别的）：运行改口径，待办不动
        WorkbenchFixRun superseded = failedRun(19L, "arch:rule:p:d", "待办不成立：仍有引用");
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_FAILED)).thenReturn(List.of(vanished, superseded));
        when(workbenchRepository.findByKey("arch:rule:p:c")).thenReturn(WorkbenchItem.builder().id(45606L)
                .itemKey("arch:rule:p:c").status(WorkbenchItem.STATUS_VANISHED).currentRunId(17L).build());
        when(workbenchRepository.findByKey("arch:rule:p:d")).thenReturn(WorkbenchItem.builder().id(45607L)
                .itemKey("arch:rule:p:d").status(WorkbenchItem.STATUS_FAILED).currentRunId(20L).build());

        service.recoverAfterRestart();

        assertEquals(WorkbenchFixRun.STATUS_INVALID, vanished.getStatus());
        assertEquals(WorkbenchFixRun.STATUS_INVALID, superseded.getStatus());
        verify(sessionRepository).updateStatus(117L, SessionStatus.DONE);
        verify(sessionRepository).updateStatus(119L, SessionStatus.DONE);
        verify(workbenchRepository, never()).updateStatus(anyLong(), anyString(), any(), any());
        verify(statusMirror, never()).onItemStatusChanged(anyString(), anyString(), any());
    }
}
