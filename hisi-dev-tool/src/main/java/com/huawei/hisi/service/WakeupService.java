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

    /** P2（2026-12-18）：编辑规则。规则必须属于该 issue；编辑不改变触发记录（last_fired_at 保留）。
     *  kind/condition/agentId 的合法性由控制器校验（与 create 同口径）。 */
    public boolean update(Long issueId, Long wakeupId, String kind, String conditionJson, String instruction, Long agentId) {
        boolean belongs = wakeupRepository.listByIssue(issueId).stream().anyMatch(w -> w.id().equals(wakeupId));
        if (!belongs) {
            return false;
        }
        return wakeupRepository.update(wakeupId, kind, conditionJson == null ? "{}" : conditionJson, instruction, agentId);
    }

    public boolean delete(Long issueId, Long wakeupId) {
        return wakeupRepository.listByIssue(issueId).stream()
                .anyMatch(w -> w.id().equals(wakeupId)) && wakeupRepository.delete(wakeupId);
    }

    // ──────────────────────────── 触发与评估 ────────────────────────────

    /** 触发一条规则：为绑定 agent 创建任务；一次性规则立即关闭。 */
    private void fire(WakeupRepository.Wakeup rule, String trigger) {
        try {
            // 2026-12-21：绑定的智能体已经被删了——建出来的任务永远没人认领，不如不建；规则停掉，免得每次评估都再试
            // （没绑智能体的规则不归这里管：界面上叫「默认智能体」）
            if (runtimeRepository.agentWasDeleted(rule.agentId())) {
                wakeupRepository.deactivate(rule.id());
                log.warn("[Wakeup] 规则 {} 已停用：绑定的智能体 {} 已被删除（issue={}）", rule.id(), rule.agentId(),
                        rule.issueId());
                return;
            }
            RuntimeRepository.TaskRow task = runtimeRepository.createTask(rule.agentId(), rule.issueId(), null);
            wakeupRepository.markFired(rule.id());
            // 系统消息（Piora 内核借鉴 P3）：转录里留一条触发来源；恢复对账按 dedup_key 判投递过没有
            runtimeRepository.appendSystemMessage(task.id(), "wakeup:" + rule.id(),
                    "唤醒规则触发（" + trigger + "），创建了本任务。");
            if (KIND_TIME_ONCE.equals(rule.kind())) {
                wakeupRepository.deactivate(rule.id());
            }
            log.info("[Wakeup] 触发 rule={} kind={} issue={} by={}", rule.id(), rule.kind(), rule.issueId(), trigger);
        } catch (Exception e) {
            log.warn("[Wakeup] 触发失败 rule={}: {}", rule.id(), e.getMessage());
        }
    }

    /** 智能体（运行时）在 issue 上发评论用的作者名；它自己的评论不唤醒自己。 */
    public static final String RUNTIME_AUTHOR = "runtime";

    /**
     * 评论钩子（事件驱动）：评论规则 + agent 自己的评论不唤醒自己 + 人工门格式不叠加。
     * 「是不是 agent 自己发的」按作者是不是运行时判断（2026-12-15 修正：以前比的是 agent 属主，
     * 属主本人作为负责人评论时规则反而不生效）。
     *
     * <p>P0-4（2026-12-18 体验轮拍板，口径 A）：只有评论里 @提及了规则绑定的智能体名才唤醒。
     * 此前「任何评论都唤醒」导致队友的验收/审阅评论连环开新 run（P3 轮实测：同一 issue 两个等待决策 run、方案互相矛盾）。
     * 规则未绑定智能体（默认智能体）时，@任意团队智能体名即触发。人工门回复（确认/驳回/追问）依然不唤醒。
     */
    public void onComment(Long issueId, String author, String body) {
        if (RUNTIME_AUTHOR.equals(author)) {
            return;
        }
        for (WakeupRepository.Wakeup rule : wakeupRepository.listActiveByKind(issueId, KIND_COMMENT)) {
            Map<String, Object> condition = parse(rule.condition());
            String onlyUser = condition.get("username") == null ? null : String.valueOf(condition.get("username"));
            if (onlyUser != null && !onlyUser.equals(author)) {
                continue; // 限某人的评论
            }
            // 人工门回复（确认/驳回/追问）触发新 run，不与唤醒叠加
            if (body != null && (body.startsWith("确认") || body.startsWith("驳回") || body.startsWith("追问"))) {
                continue;
            }
            // P0-4：@提及绑定的智能体才唤醒（未绑定的规则 = 默认智能体，@任意团队智能体即触发）
            if (!mentionsBoundAgent(body, rule)) {
                continue;
            }
            fire(rule, "comment:" + author);
        }
    }

    /** 评论正文里是否 @提及了这条规则该响应的智能体（无绑定时 @任意团队智能体即算）。 */
    private boolean mentionsBoundAgent(String body, WakeupRepository.Wakeup rule) {
        if (body == null || body.isBlank()) {
            return false;
        }
        List<String> mentions = extractMentions(body);
        if (mentions.isEmpty()) {
            return false;
        }
        if (rule.agentId() != null) {
            return agentRepository.findById(rule.agentId())
                    .map(a -> mentions.contains(a.name()))
                    .orElse(false);
        }
        return agentRepository.findAll().stream().map(AgentRepository.Agent::name).anyMatch(mentions::contains);
    }

    /** 正文里所有「@名字」提及（@ 后连续非空白字符，名字可含 -_.，到空白或标点结束）。 */
    static List<String> extractMentions(String body) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@([\\p{L}\\p{N}_\\-.]+)").matcher(body);
        while (m.find()) {
            String name = m.group(1);
            if (!name.isBlank() && !out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    /**
     * 评论里 @ 了团队智能体、却没有一条评论规则会因它触发：返回这个智能体，让发评论的人当场知道「它不会动」，
     * 并给出路（现在就交给智能体 / 添加唤醒规则）。2026-12-19 真机：@ 了智能体以为它会处理，实际什么都没发生，
     * 页面上也没有任何提示。有规则会触发、@ 的不是团队智能体、或者评论是人工门回复时返回 null。
     */
    public AgentRepository.Agent unarmedMention(Long issueId, String author, String body) {
        if (issueId == null || body == null || body.isBlank() || RUNTIME_AUTHOR.equals(author)) {
            return null;
        }
        if (body.startsWith("确认") || body.startsWith("驳回") || body.startsWith("追问")) {
            return null;
        }
        List<String> mentions = extractMentions(body);
        if (mentions.isEmpty()) {
            return null;
        }
        List<WakeupRepository.Wakeup> rules = wakeupRepository.listActiveByKind(issueId, KIND_COMMENT);
        for (AgentRepository.Agent agent : agentRepository.findAll()) {
            if (mentions.contains(agent.name()) && !commentRuleWouldWake(agent, rules, author)) {
                return agent;
            }
        }
        return null;
    }

    /** 这个 issue 上有没有评论规则会因这条评论唤醒这个智能体（与 {@link #onComment} 同一套判断）。 */
    private boolean commentRuleWouldWake(AgentRepository.Agent agent, List<WakeupRepository.Wakeup> rules, String author) {
        for (WakeupRepository.Wakeup rule : rules) {
            Map<String, Object> condition = parse(rule.condition());
            String onlyUser = condition.get("username") == null ? null : String.valueOf(condition.get("username"));
            if (onlyUser != null && !onlyUser.equals(author)) {
                continue; // 限某人的评论
            }
            // 未绑定智能体的规则 = 默认智能体，@任意团队智能体即触发
            if (rule.agentId() == null || agent.id().equals(rule.agentId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 「现在就交给智能体」：不等规则触发，直接给这个智能体排一个任务（排队 → 运行时认领）。
     * 同一个 issue 上这个智能体已经有排队或运行中的任务时不重复排，返回 null。
     */
    public RuntimeRepository.TaskRow dispatch(Long issueId, Long agentId) {
        if (issueId == null || agentId == null) {
            return null;
        }
        boolean busy = runtimeRepository.listAllTasks().stream().anyMatch(t ->
                agentId.equals(t.agentId()) && issueId.equals(t.issueId())
                        && (RuntimeRepository.STATUS_QUEUED.equals(t.status())
                                || RuntimeRepository.STATUS_DISPATCHED.equals(t.status())
                                || RuntimeRepository.STATUS_RUNNING.equals(t.status())));
        if (busy) {
            return null;
        }
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(agentId, issueId, null);
        log.info("[Wakeup] 手动派发 issue={} agent={} task={}", issueId, agentId, task.id());
        return task;
    }

    /** 这个调用人能不能把这个智能体派到任务上：管理员，或者这个智能体对 TA 可见（自己的 / 全团队共享 / 同项目）。 */
    public boolean canDispatch(Long agentId, String username, Long userId, boolean admin) {
        if (agentId == null) {
            return false;
        }
        if (admin) {
            return agentRepository.findById(agentId).isPresent();
        }
        if (username == null) {
            return false;
        }
        return agentRepository.listVisibleTo(username, userId).stream().anyMatch(a -> agentId.equals(a.id()));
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
