package com.huawei.hisi.workbench.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentflow.AgentFlowCancelRegistry;
import com.huawei.hisi.agentflow.AgentFlowCancelledException;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.model.WorkbenchStages;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import com.huawei.hisi.workbench.service.stage.StageHandler;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 修复运行的执行循环：按 {@code WorkbenchStages} 顺序推进，处理方案确认的等待/驳回、
 * 回归与 E2E 失败回到开发的迭代回路、取消与失败收尾。
 *
 * <p>每次运行在专用线程池上执行，并用 {@link AgentFlowCancelRegistry#callBound} 绑定，
 * 阶段之间的取消检查与中止接口共享同一个标记。
 *
 * <p>执行线程里维护一份「阶段键 → 产物」的全表：阶段按名取输入，不依赖上一个阶段是什么。
 * 重新进入运行（重启后继续、失败后重试）时，这份表从已落库的 CHECKPOINT 事件恢复。
 */
@Slf4j
@Component
public class FixRunRunner {

    private final WorkbenchRepository workbenchRepository;
    private final WorkbenchFixRunRepository runRepository;
    private final AgentSessionRepository sessionRepository;
    private final AgentEventRepository eventRepository;
    private final AgentFlowCancelRegistry cancelRegistry;
    private final WorkbenchEventSink events;
    private final Map<String, StageHandler> handlers;
    private final int maxIterations;
    private final ObjectMapper objectMapper;

    /** runId → 阶段登记的子进程（中止时整棵树结束） */
    private final ConcurrentHashMap<Long, List<ProcessHandle>> processes = new ConcurrentHashMap<>();

    /** 一个运行终态落库后回调（FixRunService 借此触发排队排水） */
    private volatile Consumer<Long> onRunFinished = id -> { };

    /** 一个运行停进方案确认（执行槽位释放）后回调（FixRunService 借此触发排队排水） */
    private volatile Consumer<Long> onConfirmParked = id -> { };

    private final ExecutorService pool;
    private final WorkbenchStatusMirror statusMirror;

    public FixRunRunner(WorkbenchRepository workbenchRepository,
                        WorkbenchFixRunRepository runRepository,
                        AgentSessionRepository sessionRepository,
                        AgentEventRepository eventRepository,
                        AgentFlowCancelRegistry cancelRegistry,
                        WorkbenchEventSink events,
                        List<StageHandler> stageHandlers,
                        ObjectMapper objectMapper,
                        WorkbenchStatusMirror statusMirror,
                        @Value("${workbench.fix.max-iterations:3}") int maxIterations,
                        @Value("${workbench.fix.max-concurrent-runs:2}") int maxConcurrentRuns) {
        this.workbenchRepository = workbenchRepository;
        this.runRepository = runRepository;
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.cancelRegistry = cancelRegistry;
        this.events = events;
        this.objectMapper = objectMapper;
        this.statusMirror = statusMirror;
        // 线程池大小随执行槽位数走：方案确认不再占线程，池里跑的都是真正在执行的运行
        this.pool = Executors.newFixedThreadPool(maxConcurrentRuns, r -> {
            Thread thread = new Thread(r, "fix-run");
            thread.setDaemon(true);
            return thread;
        });
        // 阶段链与回退目标都在统一声明（AgentRegistry）里；配置值作为兜底（旧部署无声明时仍可用）
        this.chain = com.huawei.hisi.agentbase.AgentRegistry.workflow("wb-autofix")
                .map(def -> List.copyOf(def.nodes()))
                .orElse(WorkbenchStages.ALL.stream().map(WorkbenchStages.Stage::key).toList());
        this.retryTarget = com.huawei.hisi.agentbase.AgentRegistry.workflow("wb-autofix")
                .flatMap(def -> java.util.Optional.ofNullable(def.policy().get("retryTarget")))
                .map(String::valueOf).orElse("develop");
        this.maxIterations = maxIterations;
        this.handlers = new HashMap<>();
        for (StageHandler handler : stageHandlers) {
            this.handlers.put(handler.key(), handler);
        }
    }

    /** 排队排水的钩子：FixRunService 在构造后注入。 */
    public void setOnRunFinished(Consumer<Long> onRunFinished) {
        this.onRunFinished = onRunFinished == null ? id -> { } : onRunFinished;
    }

    /** 停进方案确认（槽位释放）的钩子：FixRunService 在构造后注入。 */
    public void setOnConfirmParked(Consumer<Long> onConfirmParked) {
        this.onConfirmParked = onConfirmParked == null ? id -> { } : onConfirmParked;
    }

    /** 阶段链（来自统一声明的 wb-autofix 工作流）；回退目标（回归/E2E 失败回到开发）。 */
    private final List<String> chain;
    private final String retryTarget;

    public void submit(WorkbenchFixRun run) {
        pool.submit(() -> {
            try {
                cancelRegistry.callBound(run.getId(), () -> {
                    execute(run);
                    return null;
                });
            } catch (Exception e) {
                log.error("[WorkbenchFix] runId={} 执行异常", run.getId(), e);
            }
        });
    }

    public void killProcesses(long runId) {
        List<ProcessHandle> handles = processes.remove(runId);
        if (handles == null) {
            return;
        }
        for (ProcessHandle handle : handles) {
            handle.descendants().forEach(ProcessHandle::destroyForcibly);
            handle.destroyForcibly();
        }
    }

    /** 阶段登记子进程，中止时由 {@link #killProcesses} 结束。 */
    public void registerProcess(long runId, Process process) {
        processes.computeIfAbsent(runId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(process.toHandle());
    }

    private void execute(WorkbenchFixRun run) {
        WorkbenchItem item = workbenchRepository.findByKey(run.getItemKey());
        if (item == null) {
            finish(run, WorkbenchFixRun.STATUS_FAILED, "待办不存在");
            return;
        }
        // 全部阶段产物：运行中途接手时从事件表恢复，否则是空表
        List<AgentEvent> sessionEvents = run.getSessionId() == null ? List.of()
                : eventRepository.findBySessionId(run.getSessionId());
        Map<String, Object> artifacts = artifactsOf(sessionEvents, objectMapper);
        try {
            int index = run.getStageIndex();
            String rejectFeedback = latestRejectFeedback(sessionEvents);
            while (index < chain.size()) {
                if (cancelRegistry.isCurrentCancelled()) {
                    throw new AgentFlowCancelledException();
                }
                String stageKey = chain.get(index);
                StageHandler handler = handlers.get(stageKey);
                if (handler == null) {
                    finish(run, WorkbenchFixRun.STATUS_FAILED, "阶段未实现：" + stageKey);
                    return;
                }
                run.setCurrentStage(stageKey);
                run.setStageIndex(index);
                runRepository.save(run);

                events.nodeStart(run.getSessionId(), stageKey);
                StageContext ctx = new StageContext(run, item, events, artifacts, rejectFeedback);
                StageHandler.StageOutcome outcome;
                try {
                    outcome = handler.execute(ctx);
                } catch (AgentFlowCancelledException cancelled) {
                    throw cancelled;
                } catch (Exception e) {
                    log.error("[WorkbenchFix] runId={} 阶段 {} 异常", run.getId(), stageKey, e);
                    outcome = StageHandler.StageOutcome.failed("阶段异常：" + e.getMessage());
                }
                events.flush(run.getSessionId());

                if (outcome == null) {
                    finish(run, WorkbenchFixRun.STATUS_FAILED, "阶段无结果：" + stageKey);
                    return;
                }
                switch (outcome.kind()) {
                    case StageHandler.StageOutcome.FAILED -> {
                        events.error(run.getSessionId(), stageKey, outcome.message());
                        finish(run, WorkbenchFixRun.STATUS_FAILED, outcome.message());
                        return;
                    }
                    // 待办不成立：这条债不存在，不是修复失败——运行记为 INVALID，待办置为已忽略并写明理由。
                    // 不写 checkpoint：证据阶段已经把「为什么不成立」的证据包发布在 evidence 节点下，报告页靠它展示
                    case StageHandler.StageOutcome.INVALID -> {
                        finish(run, WorkbenchFixRun.STATUS_INVALID, outcome.message());
                        return;
                    }
                    case StageHandler.StageOutcome.WAIT -> {
                        events.checkpoint(run.getSessionId(), stageKey, outcome.output() == null ? Map.of() : outcome.output());
                        events.nodeComplete(run.getSessionId(), stageKey, Map.of());
                        // 方案生成期间用户可能已经请求中止：先看取消标记，别再停进去等人确认
                        if (cancelRegistry.isCurrentCancelled()) {
                            throw new AgentFlowCancelledException();
                        }
                        // 停在方案确认：状态落库后线程直接退出（不占执行线程），确认/驳回时由 FixRunService 重新提交
                        pauseForConfirm(run, item);
                        // 执行槽位释放：让排队中的运行补位
                        onConfirmParked.accept(run.getId());
                        return;
                    }
                    case StageHandler.StageOutcome.RETRY -> {
                        events.checkpoint(run.getSessionId(), stageKey, outcome.output() == null ? Map.of() : outcome.output());
                        remember(artifacts, stageKey, outcome.output());
                        if (run.getIteration() >= maxIterations) {
                            events.error(run.getSessionId(), stageKey,
                                    "已达迭代上限（" + maxIterations + "）：" + outcome.message());
                            finish(run, WorkbenchFixRun.STATUS_FAILED, outcome.message());
                            return;
                        }
                        run.setIteration(run.getIteration() + 1);
                        log.info("[WorkbenchFix] runId={} 第 {} 轮：{} 未通过，回到 {}（{}）",
                                run.getId(), run.getIteration(), stageKey, retryTarget, outcome.message());
                        events.log(run.getSessionId(), stageKey,
                                "未通过（" + outcome.message() + "），回到迭代开发（第 " + run.getIteration() + " 轮）");
                        events.flush(run.getSessionId());
                        // 回到开发时把失败详情带上：开发阶段据此知道上一轮哪里没过
                        artifacts.put("lastFailure", Map.of("stage", stageKey, "message", outcome.message()));
                        index = chain.indexOf(retryTarget);
                        continue;
                    }
                    default -> {
                        events.checkpoint(run.getSessionId(), stageKey, outcome.output() == null ? Map.of() : outcome.output());
                        events.nodeComplete(run.getSessionId(), stageKey, Map.of());
                        remember(artifacts, stageKey, outcome.output());
                        index++;
                    }
                }
                run.setStageIndex(index);
                runRepository.save(run);
            }
            finish(run, WorkbenchFixRun.STATUS_DONE, null);
        } catch (AgentFlowCancelledException cancelled) {
            log.info("[WorkbenchFix] runId={} CANCELLED by user", run.getId());
            events.flush(run.getSessionId());
            sessionRepository.updateStatus(run.getSessionId(), SessionStatus.ABORTED);
            finish(run, WorkbenchFixRun.STATUS_ABORTED, null);
        } catch (Exception e) {
            log.error("[WorkbenchFix] runId={} 运行异常", run.getId(), e);
            events.flush(run.getSessionId());
            finish(run, WorkbenchFixRun.STATUS_FAILED, "运行异常：" + e.getMessage());
        } finally {
            cancelRegistry.clear(run.getId());
            processes.remove(run.getId());
        }
    }

    /**
     * 停在方案确认：状态落库（运行 WAITING_CONFIRM、待办 WAITING、会话 WAITING_HITL）后
     * 执行线程直接退出——等待不再占用线程池槽位；确认或驳回时由 {@code FixRunService}
     * 重新提交，从当前阶段继续（驳回反馈经阶段产物恢复注入）。
     */
    private void pauseForConfirm(WorkbenchFixRun run, WorkbenchItem item) {
        run.setStatus(WorkbenchFixRun.STATUS_WAITING_CONFIRM);
        runRepository.save(run);
        syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_WAITING, run.getId());
        sessionRepository.updateStatus(run.getSessionId(), SessionStatus.WAITING_HITL);
        log.info("[WorkbenchFix] runId={} 方案就绪，等待确认（执行线程已释放）", run.getId());
    }

    private static void remember(Map<String, Object> artifacts, String stageKey, Map<String, Object> output) {
        if (output != null) {
            artifacts.put(stageKey, output);
        }
    }

    /**
     * 从会话事件里恢复各阶段产物：同一阶段多次产出时取最后一次（驳回重出、回到开发之后的那版）。
     * 事件按 seq 升序返回，后面的覆盖前面的即可。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> artifactsOf(List<AgentEvent> events, ObjectMapper objectMapper) {
        Map<String, Object> artifacts = new HashMap<>();
        for (AgentEvent event : events) {
            if (event.getType() != EventType.CHECKPOINT || event.getPayload() == null) {
                continue;
            }
            try {
                Map<?, ?> payload = objectMapper.readValue(event.getPayload(), Map.class);
                if (payload.get("nodeName") instanceof String node && payload.get("output") instanceof Map<?, ?> output) {
                    artifacts.put(node, new LinkedHashMap<>((Map<String, Object>) output));
                }
            } catch (Exception e) {
                log.debug("[WorkbenchFix] 无法解析的 CHECKPOINT 事件 id={}: {}", event.getId(), e.getMessage());
            }
        }
        return artifacts;
    }

    /**
     * 最近一次驳回反馈（{@link WorkbenchEventSink#rejectFeedback} 落的事件）：
     * 重新进入运行后带回方案生成提示词。取最新一条。
     */
    @SuppressWarnings("unchecked")
    private String latestRejectFeedback(List<AgentEvent> events) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent event = events.get(i);
            if (event.getType() != EventType.NODE_DELTA || event.getPayload() == null) {
                continue;
            }
            try {
                Map<?, ?> payload = objectMapper.readValue(event.getPayload(), Map.class);
                if ("proposal".equals(payload.get("nodeName")) && payload.get("rejectFeedback") instanceof String fb) {
                    return fb;
                }
            } catch (Exception ignored) {
                // 非 JSON 的事件跳过
            }
        }
        return null;
    }

    private void syncItemStatus(String itemKey, String status, Long runId) {
        syncItemStatus(itemKey, status, runId, null);
    }

    /**
     * 待办状态落库并回写源 issue。
     * {@code closeReason} 只在平台自动关闭待办时传入（待办不成立），其余传 null 清空旧理由。
     */
    private void syncItemStatus(String itemKey, String status, Long runId, String closeReason) {
        WorkbenchItem item = workbenchRepository.findByKey(itemKey);
        if (item == null) {
            return;
        }
        item.setStatus(status);
        if (runId != null) {
            item.setCurrentRunId(runId);
        }
        workbenchRepository.updateStatus(item.getId(), status, item.getCurrentRunId(), closeReason);
        // 2026-12-17 归一：待办状态变化回写源 issue
        statusMirror.onItemStatusChanged(itemKey, status,
                closeReason == null ? null : "待办不成立，已自动忽略并关单：" + closeReason);
    }

    private void finish(WorkbenchFixRun run, String status, String errorMessage) {
        run.setStatus(status);
        run.setErrorMessage(errorMessage);
        runRepository.save(run);
        String itemStatus;
        String closeReason = null;
        switch (status) {
            case WorkbenchFixRun.STATUS_DONE -> itemStatus = WorkbenchItem.STATUS_DONE;
            case WorkbenchFixRun.STATUS_ABORTED -> itemStatus = WorkbenchItem.STATUS_NEW;
            // 证据阶段判不成立：待办直接忽略、写明理由（可恢复），不留在「修复失败」里等重试
            case WorkbenchFixRun.STATUS_INVALID -> {
                itemStatus = WorkbenchItem.STATUS_IGNORED;
                closeReason = errorMessage;
            }
            default -> itemStatus = WorkbenchItem.STATUS_FAILED;
        }
        syncItemStatus(run.getItemKey(), itemStatus, run.getId(), closeReason);
        if (run.getSessionId() != null) {
            sessionRepository.updateStatus(run.getSessionId(), switch (status) {
                case WorkbenchFixRun.STATUS_DONE -> SessionStatus.DONE;
                case WorkbenchFixRun.STATUS_ABORTED -> SessionStatus.ABORTED;
                // 待办不成立的运行没有失败：会话按已完成收尾
                case WorkbenchFixRun.STATUS_INVALID -> SessionStatus.DONE;
                default -> SessionStatus.FAILED;
            });
        }
        log.info("[WorkbenchFix] runId={} 结束: status={} error={}", run.getId(), status, errorMessage);
        // 终态落库后通知排水：排队中的运行按先来后到补位
        onRunFinished.accept(run.getId());
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
