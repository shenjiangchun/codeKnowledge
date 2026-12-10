package com.huawei.hisi.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.WakeupRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 唤醒规则（v7.0 M2.5）：8 类条件 + 上限 32 条/issue + done 后全部关闭。
 * - 成员评论触发新 run 不与既有唤醒叠加（人工门格式评论跳过）
 * - agent 自己的评论不唤醒自己
 * 触发动作 = 为规则绑定的 agent 创建平台任务（queued）。
 */
@Slf4j
@Service
public class WakeupService {

    public static final int MAX_RULES_PER_ISSUE = 32;

    public static final String KIND_TIME_ONCE = "time_once";
    public static final String KIND_TIME_PERIODIC = "time_periodic";
    public static final String KIND_COMMENT = "comment";
    public static final String KIND_FIELD_CHANGE = "field_change";
    public static final String KIND_RUN_DONE = "run_done";
    public static final String KIND_SUBTASKS_DONE = "subtasks_done";
    public static final String KIND_MR_CI = "mr_ci";
    public static final String KIND_OTHER_ISSUE_STATUS = "other_issue_status";
    public static final String KIND_RAW_EVENT = "raw_event";

    private final WakeupRepository wakeupRepository;
    private final RuntimeRepository runtimeRepository;
    private final AgentRepository agentRepository;
    private final ObjectMapper objectMapper;

    public WakeupService(WakeupRepository wakeupRepository, RuntimeRepository runtimeRepository,
                         AgentRepository agentRepository, ObjectMapper objectMapper) {
        this.wakeupRepository = wakeupRepository;
        this.runtimeRepository = runtimeRepository;
        this.agentRepository = agentRepository;
        this.objectMapper = objectMapper;
    }

    // ──────────────────────────── 规则管理 ────────────────────────────

    public WakeupRepository.Wakeup create(Long issueId, String kind, String conditionJson,
                                          String instruction, Long agentId) {
        if (wakeupRepository.countActiveByIssue(issueId) >= MAX_RULES_PER_ISSUE) {
            throw new IllegalArgumentException("每 issue 最多 " + MAX_RULES_PER_ISSUE + " 条唤醒规则");
        }
        return wakeupRepository.create(issueId, kind, conditionJson, instruction, agentId);
    }

    public List<WakeupRepository.Wakeup> list(Long issueId) {
        return wakeupRepository.listByIssue(issueId);
    }

    public boolean delete(Long issueId, Long wakeupId) {
        return wakeupRepository.listByIssue(issueId).stream()
                .anyMatch(w -> w.id().equals(wakeupId)) && wakeupRepository.delete(wakeupId);
    }

    // ──────────────────────────── 触发与评估 ────────────────────────────

    /** 触发一条规则：为绑定 agent 创建任务；一次性规则立即关闭。 */
    private void fire(WakeupRepository.Wakeup rule, String trigger) {
        try {
            runtimeRepository.createTask(rule.agentId(), rule.issueId(), null);
            wakeupRepository.markFired(rule.id());
            if (KIND_TIME_ONCE.equals(rule.kind())) {
                wakeupRepository.deactivate(rule.id());
            }
            log.info("[Wakeup] 触发 rule={} kind={} issue={} by={}", rule.id(), rule.kind(), rule.issueId(), trigger);
        } catch (Exception e) {
            log.warn("[Wakeup] 触发失败 rule={}: {}", rule.id(), e.getMessage());
        }
    }

    /** 评论钩子（事件驱动）：评论规则 + agent 自己的评论不唤醒自己 + 人工门格式不叠加。 */
    public void onComment(Long issueId, String author, String body) {
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_COMMENT)) {
            Map<String, Object> condition = parse(rule.condition());
            String onlyUser = condition.get("username") == null ? null : String.valueOf(condition.get("username"));
            if (onlyUser != null && !onlyUser.equals(author)) {
                continue; // 限某人的评论
            }
            // agent 自己的评论不唤醒自己
            if (rule.agentId() != null && author != null) {
                AgentRepository.Agent agent = agentRepository.findById(rule.agentId()).orElse(null);
                if (agent != null && author.equals(agent.owner())) {
                    continue;
                }
            }
            // 人工门回复（确认/驳回/追问）触发新 run，不与唤醒叠加
            if (body != null && (body.startsWith("确认") || body.startsWith("驳回") || body.startsWith("追问"))) {
                continue;
            }
            fire(rule, "comment:" + author);
        }
    }

    /** 状态变化钩子：字段变化规则 + 其它 issue 状态规则；done 后全部关闭。 */
    public void onStatusChanged(Long issueId, String newStatus) {
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_FIELD_CHANGE)) {
            Map<String, Object> condition = parse(rule.condition());
            String value = condition.get("value") == null ? null : String.valueOf(condition.get("value"));
            if (value != null && value.equals(newStatus)) {
                fire(rule, "field_change:" + newStatus);
            }
        }
        // 其它 issue 状态规则：别的 issue 引用本 issue 的状态
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActive()) {
            if (!KIND_OTHER_ISSUE_STATUS.equals(rule.kind())) {
                continue;
            }
            Map<String, Object> condition = parse(rule.condition());
            String refIssue = condition.get("issueId") == null ? null : String.valueOf(condition.get("issueId"));
            String refStatus = condition.get("status") == null ? null : String.valueOf(condition.get("status"));
            if (String.valueOf(issueId).equals(refIssue) && newStatus.equals(refStatus)) {
                fire(rule, "other_issue_status");
            }
        }
        if ("done".equals(newStatus)) {
            wakeupRepository.deactivateByIssue(issueId);
        }
    }

    /** 运行结束钩子（RuntimeProtocolService.complete 调用）。 */
    public void onRunDone(Long issueId) {
        if (issueId == null) {
            return;
        }
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_RUN_DONE)) {
            fire(rule, "run_done");
        }
    }

    /** 子任务收齐钩子（依赖收齐事件时调用）。 */
    public void onSubtasksDone(Long issueId) {
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_SUBTASKS_DONE)) {
            fire(rule, "subtasks_done");
        }
    }

    /** 关联 MR 合并钩子（v7.0 M2.6：CodeHub webhook 合并事件调用，须在 done 关闭规则之前）。 */
    public void onMrMerged(Long issueId) {
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_MR_CI)) {
            fire(rule, "mr_merged");
        }
    }

    /** 周期扫描：一次性到期触发、周期到点触发。 */
    public void sweep() {
        long now = System.currentTimeMillis() / 1000;
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActive()) {
            Map<String, Object> condition = parse(rule.condition());
            try {
                if (KIND_TIME_ONCE.equals(rule.kind())) {
                    long at = Long.parseLong(String.valueOf(condition.getOrDefault("at", "0")));
                    if (at > 0 && at <= now) {
                        fire(rule, "time_once");
                    }
                } else if (KIND_TIME_PERIODIC.equals(rule.kind())) {
                    long interval = Long.parseLong(String.valueOf(condition.getOrDefault("intervalSeconds", "0")));
                    if (interval <= 0) {
                        continue;
                    }
                    long last = rule.lastFiredAt() == null ? 0 : rule.lastFiredAt();
                    if (now - last >= interval) {
                        fire(rule, "time_periodic");
                    }
                }
            } catch (NumberFormatException e) {
                log.debug("[Wakeup] 条件解析失败 rule={}", rule.id());
            }
        }
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
