package com.huawei.hisi.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

/**
 * 人工门回复处理（v7.0 M2.9 多 run 模型）：
 * - 决策人评论「确认 A / 驳回：原因 / 追问：问题」→ 更新现场并创建新 run（排队）；追问先答复再回到人工门
 * - 等待超时（7 天）仅再提醒一次，不自动放行/取消
 * 注意与唤醒规则的分工：门格式评论不触发 comment 唤醒（WakeupService 已跳过），
 * 而由本服务承接「续接同一修复链」的语义。
 */
@Slf4j
@Service
public class RuntimeGateService {

    public static final long GATE_REMIND_AFTER_SECONDS = 7L * 24 * 3600;

    private final ChainStateRepository chainStateRepository;
    private final RuntimeRepository runtimeRepository;
    private final IssueRepository issueRepository;
    private final ObjectMapper objectMapper;

    public RuntimeGateService(ChainStateRepository chainStateRepository, RuntimeRepository runtimeRepository,
                              IssueRepository issueRepository, ObjectMapper objectMapper) {
        this.chainStateRepository = chainStateRepository;
        this.runtimeRepository = runtimeRepository;
        this.issueRepository = issueRepository;
        this.objectMapper = objectMapper;
    }

    /** 评论钩子：仅当该 issue 链停在 GATE 且评论是门格式时生效。 */
    public void onGateReply(Long issueId, String body) {
        if (issueId == null || body == null) {
            return;
        }
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(issueId).orElse(null);
        if (state == null || !HiSiChainEngine.STAGE_GATE.equals(state.stage())) {
            return;
        }
        String trimmed = body.strip();
        Map<String, Object> ctx = parse(state.stateJson());
        String nextStage;
        if (trimmed.startsWith("确认")) {
            nextStage = HiSiChainEngine.STAGE_SPEC;
            log.info("[HiSiRuntime] 人工门确认 issue={} → SPEC", issueId);
        } else if (trimmed.startsWith("驳回")) {
            String reason = trimmed.substring("驳回".length()).strip();
            // 驳回必须带原因：没有原因的驳回对模型没有任何指导（2026-12-16 角色复测实锤：只写「驳回」二字也重出方案）
            if (reason.isEmpty()) {
                issueRepository.addComment(issueId, "runtime",
                        "收到「驳回」，但没有写原因。请回复「驳回：原因」——说明哪里不对，智能体才能照着改。");
                log.info("[HiSiRuntime] 人工门驳回缺原因 issue={}，已提醒补原因", issueId);
                return;
            }
            nextStage = HiSiChainEngine.STAGE_PLAN;
            ctx.put("feedback", trimmed);
            log.info("[HiSiRuntime] 人工门驳回 issue={} → PLAN（带反馈重出）", issueId);
        } else if (trimmed.startsWith("追问")) {
            // 起一步专门答复（答完回到人工门继续等）。以前直接回到 GATE，结果是原样重发一遍方案，
            // 问题没有任何人回答（2026-12-14 真机实测）。
            nextStage = HiSiChainEngine.STAGE_ANSWER;
            ctx.put("question", trimmed);
            log.info("[HiSiRuntime] 人工门追问 issue={} → ANSWER（答复后回到 GATE）", issueId);
        } else {
            return;
        }
        // 2026-12-21：这条链绑定的智能体已经被删了——续接任务没有人会认领，决策人的回复不能就这么没了：
        // 不建任务，把停在人工门上的那个任务按失败收尾并写明原因、现场清掉（不再每周提醒），再在 issue 上留一条评论说怎么办
        if (runtimeRepository.agentWasDeleted(state.agentId())) {
            failWaiting(issueId, "智能体已被删除，这条回复没有被执行");
            chainStateRepository.delete(issueId);   // 现场清掉：不再每周提醒一个没有人能接着跑的门
            issueRepository.addComment(issueId, "runtime",
                    "收到「" + trimmed + "」，但这条修复链绑定的智能体已被删除，没有人会接着跑，这条回复没有被执行。"
                            + "要继续，请在 issue 上重新派给一个智能体。");
            log.warn("[HiSiRuntime] 人工门回复没有被执行 issue={}：智能体 {} 已删除", issueId, state.agentId());
            return;
        }
        chainStateRepository.upsert(issueId, state.agentId(), nextStage, write(ctx));
        // 新 run：同一 issue 的续接任务（运行时恢复后宽限内认领，离线等待语义由队列+租约承担）
        RuntimeRepository.TaskRow follow = runtimeRepository.createTask(state.agentId(), issueId, null);
        // 最终轮 #9：等决策的那个任务按结论收尾——「方案已确认 / 已驳回 / 已追问」，而不是含糊的「已被新方案取代」
        resolveWaiting(issueId, decisionLabel(trimmed) + " · 后续见任务 #" + follow.id());
        log.info("[HiSiRuntime] 门回复创建续接任务 task={} issue={} stage={}", follow.id(), issueId, nextStage);
    }

    /** 门回复对应的结论标签。 */
    static String decisionLabel(String reply) {
        if (reply.startsWith("确认")) {
            return "方案已确认";
        }
        if (reply.startsWith("驳回")) {
            return "方案已驳回";
        }
        return "决策人追问，待答复";
    }

    /** 停在这个 issue 人工门上的任务：补一条决策说明、按成功收尾（它这一轮的工作完成了，结论是决策人给的）。 */
    private void resolveWaiting(Long issueId, String decision) {
        finishWaiting(issueId, decision, RuntimeRepository.STATUS_SUCCEEDED, null);
    }

    /** 同上，但按失败收尾并写明原因（决策人的回复没能被执行时用）。 */
    private void failWaiting(Long issueId, String note) {
        finishWaiting(issueId, note, RuntimeRepository.STATUS_FAILED, note);
    }

    private void finishWaiting(Long issueId, String decision, String status, String failureReason) {
        for (RuntimeRepository.TaskRow task : runtimeRepository.listAllTasks()) {
            if (!issueId.equals(task.issueId()) || !RuntimeRepository.STATUS_WAITING_DECISION.equals(task.status())) {
                continue;
            }
            runtimeRepository.appendMessage(task.id(), runtimeRepository.listMessages(task.id()).size() + 1,
                    RuntimeRepository.MESSAGE_DECISION, decision, false, null);
            runtimeRepository.setStatus(task.id(), status, failureReason);
        }
    }

    /** 7 天未决策仅再提醒一次（不自动放行/取消）。 */
    public void remindOverdue() {
        long now = System.currentTimeMillis() / 1000;
        for (ChainStateRepository.ChainState state : chainStateRepository.listWaitingGate()) {
            if (state.gatePostedAt() == null || now - state.gatePostedAt() < GATE_REMIND_AFTER_SECONDS) {
                continue;
            }
            if (state.lastRemindedAt() != null && now - state.lastRemindedAt() < GATE_REMIND_AFTER_SECONDS) {
                continue;
            }
            issueRepository.addComment(state.issueId(), "runtime",
                    "方案等待决策已超 7 天：请回复「确认 A / 驳回：原因 / 追问：问题」（仅提醒，不自动放行）");
            chainStateRepository.markReminded(state.issueId());
            log.info("[HiSiRuntime] 人工门超时提醒 issue={}", state.issueId());
        }
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<HashMap<String, Object>>() {});
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    private String write(Map<String, Object> ctx) {
        try {
            return objectMapper.writeValueAsString(ctx);
        } catch (Exception e) {
            return "{}";
        }
    }
}
