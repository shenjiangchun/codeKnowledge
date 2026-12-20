package com.huawei.hisi.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.IssueTransitionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 智能体运行期间 issue 的状态（最终轮 #11，2026-12-20）。
 *
 * <p>任务开始跑：issue 从待规划 / 待办转「进行中」（2026-12-19 真机：智能体从头跑到尾，issue 一直显示「待办」）。
 * 失败、取消收尾：退回待办；交付：待验收（原有逻辑，不在这里）。停在人工门时保持「进行中」——事情在办，等人拍板。
 *
 * <p>只退自己转过的：现场里记着 {@link #KEY}，人工自己改成「进行中」的不动。</p>
 *
 * <p>「退回」不能只靠引擎收尾——外部运行时上报失败、离线超宽限被清扫器判失败、后端重启把运行中的任务判失败，
 * 都绕过引擎。所以平台 worker 定期调 {@link #reconcile()}：现场里挂着标记、issue 上却没有任何在途任务、
 * 链也不停在人工门的，一律退回。</p>
 */
@Slf4j
@Service
public class AgentRunIssueStatus {

    /** 现场里的标记：issue 的「进行中」是智能体转的。 */
    static final String KEY = "agentInProgress";

    private final ChainStateRepository chainStateRepository;
    private final RuntimeRepository runtimeRepository;
    private final IssueTransitionService issueTransitionService;
    private final ObjectMapper objectMapper;

    public AgentRunIssueStatus(ChainStateRepository chainStateRepository, RuntimeRepository runtimeRepository,
                               IssueTransitionService issueTransitionService, ObjectMapper objectMapper) {
        this.chainStateRepository = chainStateRepository;
        this.runtimeRepository = runtimeRepository;
        this.issueTransitionService = issueTransitionService;
        this.objectMapper = objectMapper;
    }

    /** 任务开始跑：待规划 / 待办 → 进行中，并在现场里记下是自己转的（随现场一起落库）。 */
    public void markStarted(TeamIssue issue, Map<String, Object> ctx) {
        String status = issue.status() == null ? "todo" : issue.status();
        if (!"todo".equals(status) && !"backlog".equals(status)) {
            return;
        }
        if (issueTransitionService.applyStatus(issue.id(), "in_progress", "runtime", null)) {
            ctx.put(KEY, true);
            log.info("[HiSiRuntime] 智能体开始处理 issue={} → 进行中", issue.id());
        }
    }

    /** 引擎自己的失败 / 取消收尾：立即退回待办（只退自己转过的）。 */
    public void release(Long issueId) {
        if (issueId == null) {
            return;
        }
        try {
            Optional<ChainStateRepository.ChainState> found = chainStateRepository.findByIssue(issueId);
            if (found.isEmpty()) {
                return;
            }
            Map<String, Object> ctx = parse(found.get().stateJson());
            if (!Boolean.TRUE.equals(ctx.remove(KEY))) {
                return;
            }
            chainStateRepository.upsert(issueId, found.get().agentId(), found.get().stage(), write(ctx));
            issueTransitionService.applyStatus(issueId, "todo", "runtime", null);
            log.info("[HiSiRuntime] 智能体的运行结束，issue={} 退回待办", issueId);
        } catch (Exception e) {
            // 状态对账失败只记录：不能影响任务本身的收尾，下一次对账会再试
            log.warn("[HiSiRuntime] issue 状态退回失败 issue={}: {}", issueId, e.getMessage());
        }
    }

    /**
     * 周期对账：现场里挂着标记、issue 上没有任何在途任务（含等待决策的）的，退回待办。返回退回的条数。
     * 人工门那条有等待决策的任务在途，不会被选中；就算撞上「决策刚落下、续接任务还没建」的一瞬间，
     * 续接任务开跑时也会把待办重新转成进行中，自愈。
     */
    public int reconcile() {
        int released = 0;
        try {
            List<RuntimeRepository.TaskRow> all = runtimeRepository.listAllTasks();
            for (ChainStateRepository.ChainState state : chainStateRepository.listAll()) {
                if (!Boolean.TRUE.equals(parse(state.stateJson()).get(KEY))) {
                    continue;
                }
                if (hasActiveTask(all, state.issueId())) {
                    continue;
                }
                release(state.issueId());
                released++;
            }
        } catch (Exception e) {
            log.warn("[HiSiRuntime] issue 状态对账异常: {}", e.getMessage());
        }
        return released;
    }

    /** 决策人放弃了这个方案（取消等待决策的任务）：issue 退回待办，现场清掉——下次派发从头开始。 */
    public void abandon(Long issueId) {
        release(issueId);
        chainStateRepository.delete(issueId);
    }

    /** 在途任务：排队 / 已派发 / 运行中 / 等待决策。 */
    static boolean hasActiveTask(List<RuntimeRepository.TaskRow> all, Long issueId) {
        for (RuntimeRepository.TaskRow task : all) {
            if (issueId.equals(task.issueId())
                    && (RuntimeRepository.STATUS_QUEUED.equals(task.status())
                    || RuntimeRepository.STATUS_DISPATCHED.equals(task.status())
                    || RuntimeRepository.STATUS_RUNNING.equals(task.status())
                    || RuntimeRepository.STATUS_WAITING_DECISION.equals(task.status()))) {
                return true;
            }
        }
        return false;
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
