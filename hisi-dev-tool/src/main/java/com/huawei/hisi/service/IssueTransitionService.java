package com.huawei.hisi.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * issue 状态流转的完整副作用（v7.0 M2.8 提取，供 IssueController 与 agent 工具共用）：
 * revision 防覆盖 + 时间线 + done 时依赖收齐/子任务收齐 + 唤醒规则（字段变化/done 关闭）。
 * 2026-12-17：debt 类型的 issue 状态变化同步回写技术债待办（待办与 issue 状态归一）。
 */
@Slf4j
@Service
public class IssueTransitionService {

    private final IssueRepository issueRepository;
    private final WakeupService wakeupService;
    /** @Lazy：镜像服务依赖本服务（待办→issue 方向），直接注入会成环。 */
    private final com.huawei.hisi.workbench.service.WorkbenchStatusMirror statusMirror;

    public IssueTransitionService(IssueRepository issueRepository, WakeupService wakeupService,
                                  @Lazy com.huawei.hisi.workbench.service.WorkbenchStatusMirror statusMirror) {
        this.issueRepository = issueRepository;
        this.wakeupService = wakeupService;
        this.statusMirror = statusMirror;
    }

    /**
     * 执行状态流转。expectedRevision 为 null 时用当前 revision（不做防覆盖）。
     *
     * @return false = issue 不存在或 revision 冲突（调用方按 409/404 处理）
     */
    public boolean applyStatus(Long issueId, String status, String actor, Integer expectedRevision) {
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty()) {
            return false;
        }
        TeamIssue issue = found.get();
        int revision = expectedRevision == null ? issue.revision() : expectedRevision;
        boolean ok = issueRepository.setStatus(issueId, revision, status);
        if (!ok) {
            return false;
        }
        issueRepository.recordEvent(issueId, actor, "status", issue.status(), status);
        if ("done".equals(status)) {
            emitDependencyResolvedEvents(issueId);
            // v7.0 M2.5：子任务收齐 → 父 issue 的 subtasks_done 唤醒规则
            if (issue.parentId() != null) {
                Optional<TeamIssue> parent = issueRepository.findById(issue.parentId());
                if (parent.isPresent() && issueRepository.listChildren(parent.get().id()).stream()
                        .allMatch(c -> "done".equals(c.status()))) {
                    wakeupService.onSubtasksDone(parent.get().id());
                }
            }
        }
        // v7.0 M2.5：字段变化 / 其它 issue 状态 / done 后关闭唤醒规则
        wakeupService.onStatusChanged(issueId, status);
        // 2026-12-17 归一：debt issue（技术债待办的映射来源）状态变化回写待办
        if ("debt".equals(issue.type())) {
            statusMirror.onIssueStatusChanged(issueId, status);
        }
        return true;
    }

    /**
     * 依赖收齐事件（v7.0 M1.4）：本 issue 进入 done 后，所有被它阻塞且已无未解阻依赖的
     * issue 各记一条 dependencies_resolved 事件（幂等，只发一次）+ subtasks_done 唤醒。
     */
    private void emitDependencyResolvedEvents(Long doneIssueId) {
        for (TeamIssue unblocked : issueRepository.findResolvedBlockersOf(doneIssueId)) {
            if (!issueRepository.hasEvent(unblocked.id(), "dependencies_resolved")) {
                issueRepository.recordEvent(unblocked.id(), null, "dependencies_resolved", "blocked", "open");
                log.info("[Issue] 依赖收齐 issue={} (blocker={} done)", unblocked.id(), doneIssueId);
            }
            wakeupService.onSubtasksDone(unblocked.id());
        }
    }
}
