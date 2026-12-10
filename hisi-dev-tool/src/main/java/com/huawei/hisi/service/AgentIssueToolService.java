package com.huawei.hisi.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;

/**
 * agent 的 issue 工具（v7.0 M2.8）：issue_get / issue_comment / issue_set_status /
 * issue_wakeup / run_log —— 经运行时本机代理调用，带任务令牌（控制器校验）。
 * 权限语义：运行只能操作自己绑定的 issue；目标是其它 issue 一律拒绝（越权）。
 * 评论作者取 agent 属主（agent 自己的评论不唤醒自己，由 WakeupService.onComment 保证）。
 */
@Slf4j
@Service
public class AgentIssueToolService {

    private final IssueRepository issueRepository;
    private final WakeupService wakeupService;
    private final AgentRepository agentRepository;
    private final RuntimeRepository runtimeRepository;
    private final IssueTransitionService issueTransitionService;

    public AgentIssueToolService(IssueRepository issueRepository, WakeupService wakeupService,
                                 AgentRepository agentRepository, RuntimeRepository runtimeRepository,
                                 IssueTransitionService issueTransitionService) {
        this.issueRepository = issueRepository;
        this.wakeupService = wakeupService;
        this.agentRepository = agentRepository;
        this.runtimeRepository = runtimeRepository;
        this.issueTransitionService = issueTransitionService;
    }

    public enum ToolResult { OK, ACCESS_DENIED, NOT_FOUND, BAD_REQUEST }

    public record ToolOutcome(ToolResult result, Object data, String message) {}

    /** 目标 issue 裁决：缺省 = 任务绑定的 issue；其它 issue 一律越权。 */
    private ToolOutcome resolveIssue(RuntimeRepository.TaskRow task, Long targetIssueId) {
        if (task.issueId() == null) {
            return new ToolOutcome(ToolResult.ACCESS_DENIED, null, "本运行未绑定 issue，不可使用 issue 工具");
        }
        Long effective = targetIssueId == null ? task.issueId() : targetIssueId;
        if (!effective.equals(task.issueId())) {
            return new ToolOutcome(ToolResult.ACCESS_DENIED, null,
                    "越权：本运行仅可操作绑定的 issue #" + task.issueId());
        }
        if (issueRepository.findById(effective).isEmpty()) {
            return new ToolOutcome(ToolResult.NOT_FOUND, null, "issue 不存在");
        }
        return new ToolOutcome(ToolResult.OK, effective, null);
    }

    private String actorName(RuntimeRepository.TaskRow task) {
        if (task.agentId() != null) {
            Optional<AgentRepository.Agent> agent = agentRepository.findById(task.agentId());
            if (agent.isPresent() && agent.get().owner() != null) {
                return agent.get().owner();
            }
        }
        return "agent#task" + task.id();
    }

    public ToolOutcome issueGet(RuntimeRepository.TaskRow task, Long targetIssueId) {
        ToolOutcome resolved = resolveIssue(task, targetIssueId);
        if (resolved.result() != ToolResult.OK) {
            return resolved;
        }
        Long issueId = (Long) resolved.data();
        TeamIssue issue = issueRepository.findById(issueId).orElseThrow();
        return new ToolOutcome(ToolResult.OK, Map.of(
                "issue", issue,
                "properties", issueRepository.listProperties(issueId),
                "events", issueRepository.listEvents(issueId),
                "comments", issueRepository.listComments(issueId)), null);
    }

    public ToolOutcome issueComment(RuntimeRepository.TaskRow task, String body) {
        ToolOutcome resolved = resolveIssue(task, null);
        if (resolved.result() != ToolResult.OK) {
            return resolved;
        }
        if (body == null || body.isBlank()) {
            return new ToolOutcome(ToolResult.BAD_REQUEST, null, "评论内容不能为空");
        }
        Long issueId = (Long) resolved.data();
        String author = actorName(task);
        IssueRepository.Comment comment = issueRepository.addComment(issueId, author, body);
        wakeupService.onComment(issueId, author, body);
        return new ToolOutcome(ToolResult.OK, comment, null);
    }

    public ToolOutcome issueSetStatus(RuntimeRepository.TaskRow task, String status) {
        ToolOutcome resolved = resolveIssue(task, null);
        if (resolved.result() != ToolResult.OK) {
            return resolved;
        }
        if (status == null || !IssueRepository.STATUSES.contains(status)) {
            return new ToolOutcome(ToolResult.BAD_REQUEST, null, "status 只允许 " + IssueRepository.STATUSES);
        }
        Long issueId = (Long) resolved.data();
        boolean ok = issueTransitionService.applyStatus(issueId, status, "agent:" + actorName(task), null);
        if (!ok) {
            return new ToolOutcome(ToolResult.BAD_REQUEST, null, "状态流转冲突，请重试");
        }
        return new ToolOutcome(ToolResult.OK, issueRepository.findById(issueId).orElseThrow(), null);
    }

    public ToolOutcome issueWakeup(RuntimeRepository.TaskRow task, String kind, String condition, Long agentId) {
        ToolOutcome resolved = resolveIssue(task, null);
        if (resolved.result() != ToolResult.OK) {
            return resolved;
        }
        Long issueId = (Long) resolved.data();
        try {
            return new ToolOutcome(ToolResult.OK,
                    wakeupService.create(issueId, kind, condition, null, agentId), null);
        } catch (IllegalArgumentException e) {
            return new ToolOutcome(ToolResult.BAD_REQUEST, null, e.getMessage());
        }
    }

    /** 读运行转录：任务消息 + 状态。 */
    public ToolOutcome runLog(RuntimeRepository.TaskRow task) {
        return new ToolOutcome(ToolResult.OK, Map.of(
                "taskId", task.id(),
                "status", task.status(),
                "messages", runtimeRepository.listMessages(task.id())), null);
    }

    /**
     * 取证包（v7.0 M2.9）：issue 明细 + 事件 + 评论 + 证据来源说明。
     * 图谱影响面/日志根因/规则来源待内网只读 MCP 面（挂起），此处如实标注不可用。
     */
    public ToolOutcome evidence(RuntimeRepository.TaskRow task, Long targetIssueId) {
        ToolOutcome resolved = resolveIssue(task, targetIssueId);
        if (resolved.result() != ToolResult.OK) {
            return resolved;
        }
        Long issueId = (Long) resolved.data();
        TeamIssue issue = issueRepository.findById(issueId).orElseThrow();
        return new ToolOutcome(ToolResult.OK, Map.of(
                "issue", issue,
                "events", issueRepository.listEvents(issueId),
                "comments", issueRepository.listComments(issueId),
                "sources", Map.of(
                        "kg", "unavailable-offline",   // 图谱影响面：内网只读 MCP 面（挂起待内网）
                        "log", "unavailable-offline",  // 日志根因：挂起待内网
                        "rules", "issue-evidence-fields")), null);
    }
}
