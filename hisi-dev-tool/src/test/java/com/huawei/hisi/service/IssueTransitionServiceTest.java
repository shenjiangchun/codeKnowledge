package com.huawei.hisi.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 状态流转副作用（v7.0 M2.8 提取）：时间线 / done 依赖收齐 / 子任务收齐 / 唤醒钩子。
 */
class IssueTransitionServiceTest {

    private IssueRepository issueRepository;
    private WakeupService wakeupService;
    private com.huawei.hisi.workbench.service.WorkbenchStatusMirror statusMirror;
    private IssueTransitionService service;

    @BeforeEach
    void setUp() {
        issueRepository = mock(IssueRepository.class);
        wakeupService = mock(WakeupService.class);
        statusMirror = mock(com.huawei.hisi.workbench.service.WorkbenchStatusMirror.class);
        service = new IssueTransitionService(issueRepository, wakeupService, statusMirror);
    }

    private TeamIssue issue(Long id, String status) {
        return new TeamIssue(id, 1, "p1", "task", "标题", null, status, "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
    }

    private TeamIssue issueWithParent(Long id, String status, Long parentId) {
        return new TeamIssue(id, 1, "p1", "task", "标题", null, status, "medium",
                null, null, "alice", null, null, null, null, parentId, 1, 1L, 1L, List.of());
    }

    @Test
    @DisplayName("流转成功：时间线 + 字段变化唤醒钩子")
    void appliesStatus() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, "todo")));
        when(issueRepository.setStatus(10L, 1, "in_progress")).thenReturn(true);

        assertTrue(service.applyStatus(10L, "in_progress", "alice", null));
        verify(issueRepository).setStatus(10L, 1, "in_progress");
        verify(issueRepository).recordEvent(10L, "alice", "status", "todo", "in_progress");
        verify(wakeupService).onStatusChanged(10L, "in_progress");
    }

    @Test
    @DisplayName("revision 冲突 / issue 不存在 → false（不触发任何副作用）")
    void conflictOrMissing() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, "todo")));
        when(issueRepository.setStatus(10L, 5, "done")).thenReturn(false);
        assertFalse(service.applyStatus(10L, "done", "alice", 5));
        verify(wakeupService, never()).onStatusChanged(anyLong(), anyString());

        when(issueRepository.findById(99L)).thenReturn(Optional.empty());
        assertFalse(service.applyStatus(99L, "done", "alice", null));
    }

    @Test
    @DisplayName("done：依赖收齐事件 + 子任务收齐唤醒（父 issue）+ 规则关闭")
    void doneSideEffects() {
        TeamIssue child = issueWithParent(11L, "todo", 12L);
        when(issueRepository.findById(11L)).thenReturn(Optional.of(child));
        when(issueRepository.setStatus(11L, 1, "done")).thenReturn(true);
        TeamIssue parent = issueWithParent(12L, "open", null);
        when(issueRepository.findById(12L)).thenReturn(Optional.of(parent));
        when(issueRepository.listChildren(12L)).thenReturn(List.of(
                new TeamIssue(11L, 2, "p1", "task", "子1", null, "done", "medium",
                        null, null, "alice", null, null, null, null, 12L, 2, 1L, 1L, List.of()),
                new TeamIssue(13L, 3, "p1", "task", "子2", null, "done", "medium",
                        null, null, "alice", null, null, null, null, 12L, 1, 1L, 1L, List.of())));
        TeamIssue unblocked = issue(14L, "open");
        when(issueRepository.findResolvedBlockersOf(11L)).thenReturn(List.of(unblocked));
        when(issueRepository.hasEvent(14L, "dependencies_resolved")).thenReturn(false);

        assertTrue(service.applyStatus(11L, "done", "alice", null));
        verify(issueRepository).recordEvent(14L, null, "dependencies_resolved", "blocked", "open");
        verify(wakeupService).onSubtasksDone(14L);
        verify(wakeupService).onSubtasksDone(12L);
        verify(wakeupService).onStatusChanged(11L, "done");
    }

    @Test
    @DisplayName("非 done 状态不触发依赖收齐")
    void nonDoneNoDependencies() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, "todo")));
        when(issueRepository.setStatus(10L, 1, "in_review")).thenReturn(true);
        assertTrue(service.applyStatus(10L, "in_review", "alice", null));
        verify(issueRepository, never()).findResolvedBlockersOf(anyLong());
        verify(wakeupService, never()).onSubtasksDone(anyLong());
    }

    @Test
    @DisplayName("2026-12-17 归一：debt issue 状态变化回写待办")
    void debtIssueMirrorsToWorkbenchItem() {
        TeamIssue debt = new TeamIssue(10L, 1, "p1", "debt", "标题", null, "todo", "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
        when(issueRepository.findById(10L)).thenReturn(Optional.of(debt));
        when(issueRepository.setStatus(10L, 1, "in_progress")).thenReturn(true);
        assertTrue(service.applyStatus(10L, "in_progress", "alice", null));
        verify(statusMirror).onIssueStatusChanged(10L, "in_progress");
    }

    @Test
    @DisplayName("非 debt issue 不触发待办回写")
    void nonDebtIssueSkipsMirror() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, "todo")));
        when(issueRepository.setStatus(10L, 1, "done")).thenReturn(true);
        assertTrue(service.applyStatus(10L, "done", "alice", null));
        verify(statusMirror, never()).onIssueStatusChanged(anyLong(), anyString());
    }
}
