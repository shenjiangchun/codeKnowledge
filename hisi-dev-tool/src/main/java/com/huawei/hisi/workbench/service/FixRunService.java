package com.huawei.hisi.workbench.service;

import com.huawei.hisi.agentflow.AgentFlowCancelRegistry;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.SessionMappingService;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.util.Objects;
import java.util.UUID;

/**
 * 修复运行的状态机服务。运行由 {@link FixRunRunner} 在线程池上推进；
 * 本类负责创建会话与运行、确认/驳回/中止/继续的入口校验、排队排水，以及后端重启后的状态恢复。
 *
 * <p>方案确认不再占执行线程：runner 停在「方案确认」后落库并退出，确认或驳回时
 * 由这里把运行重新提交给 runner，从当前阶段继续。在途修复满员时，新运行进入
 * QUEUED 排队，等一个执行槽位空出来按先来后到启动。
 */
@Slf4j
@Service
public class FixRunService {

    private final WorkbenchRepository workbenchRepository;
    private final WorkbenchFixRunRepository runRepository;
    private final AgentSessionRepository sessionRepository;
    private final SessionMappingService sessionMappingService;
    private final AgentFlowCancelRegistry cancelRegistry;
    private final FixRunRunner runner;
    private final WorkbenchEventSink events;

    private final WorkbenchStatusMirror statusMirror;

    private final int maxConcurrentRuns;
    private final boolean pushEnabled;

    public FixRunService(WorkbenchRepository workbenchRepository,
                         WorkbenchFixRunRepository runRepository,
                         AgentSessionRepository sessionRepository,
                         SessionMappingService sessionMappingService,
                         AgentFlowCancelRegistry cancelRegistry,
                         FixRunRunner runner,
                         WorkbenchEventSink events,
                         WorkbenchStatusMirror statusMirror,
                         @Value("${workbench.fix.max-concurrent-runs:2}") int maxConcurrentRuns,
                         @Value("${workbench.fix.push-enabled:true}") boolean pushEnabled) {
        this.workbenchRepository = workbenchRepository;
        this.runRepository = runRepository;
        this.sessionRepository = sessionRepository;
        this.sessionMappingService = sessionMappingService;
        this.cancelRegistry = cancelRegistry;
        this.runner = runner;
        this.events = events;
        this.statusMirror = statusMirror;
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.pushEnabled = pushEnabled;
        // 任一运行终态落库、或停进方案确认（执行槽位释放）时，让排队中的运行补位
        this.runner.setOnRunFinished(id -> drain());
        this.runner.setOnConfirmParked(id -> drain());
    }

    /** 后端重启：RUNNING 的运行不再有执行线程，标成 INTERRUPTED 等手动继续；排队行保留并重新排水。 */
    @PostConstruct
    public void recoverAfterRestart() {
        int interrupted = 0;
        for (WorkbenchFixRun run : runRepository.listActive()) {
            if (WorkbenchFixRun.STATUS_RUNNING.equals(run.getStatus())) {
                run.setStatus(WorkbenchFixRun.STATUS_INTERRUPTED);
                runRepository.save(run);
                interrupted++;
            }
        }
        if (interrupted > 0) {
            log.info("[WorkbenchFix] 重启恢复：{} 个运行标为 INTERRUPTED，等待手动继续", interrupted);
        }
        migrateLegacyInvalidRuns();
        // 被中断的运行让出了执行槽位，排队中的按先来后到补位
        drain();
    }

    /**
     * 历史数据订正（2026-12-20 拍板 B 落地前的旧口径）：那时证据阶段判「待办不成立」的运行按「失败」收尾，
     * 待办留在「修复失败」里算未完成、还给「继续」。启动时把这些运行改成 INVALID、仍停在失败态的待办改成已忽略
     * （理由沿用当时的结论，可恢复），会话按完成收尾并回写源 issue。
     * 待办已经被后续运行或人工处理过的（不是失败态、或当前运行已换成别的）不动。
     */
    void migrateLegacyInvalidRuns() {
        int runs = 0;
        for (WorkbenchFixRun run : runRepository.listByStatus(WorkbenchFixRun.STATUS_FAILED)) {
            String reason = run.getErrorMessage();
            if (reason == null || !reason.startsWith(WorkbenchFixRun.INVALID_REASON_PREFIX)) {
                continue;
            }
            run.setStatus(WorkbenchFixRun.STATUS_INVALID);
            runRepository.save(run);
            runs++;
            if (run.getSessionId() != null) {
                sessionRepository.updateStatus(run.getSessionId(), SessionStatus.DONE);
            }
            WorkbenchItem item = workbenchRepository.findByKey(run.getItemKey());
            if (item != null && WorkbenchItem.STATUS_FAILED.equals(item.getStatus())
                    && Objects.equals(item.getCurrentRunId(), run.getId())) {
                workbenchRepository.updateStatus(item.getId(), WorkbenchItem.STATUS_IGNORED, run.getId(), reason);
                statusMirror.onItemStatusChanged(run.getItemKey(), WorkbenchItem.STATUS_IGNORED,
                        "待办不成立，已自动忽略并关单：" + reason);
            }
        }
        if (runs > 0) {
            log.info("[WorkbenchFix] 历史订正：{} 个旧口径下按失败收尾的「待办不成立」运行改为 INVALID，待办改为已忽略", runs);
        }
    }

    /**
     * 启动一次自动修复。在途（RUNNING）满员时创建 QUEUED 运行行排队，
     * 槽位空出来后由 {@link #drain()} 启动。返回 null 表示校验失败。
     */
    public StartResult start(String itemKey, boolean pushRequested) {
        return start(itemKey, pushRequested, null);
    }

    /** 带发起者的启动（P0-2 待确认中心按归属过滤；{@code createdBy} 为 null 时视为系统/管理员级）。 */
    public StartResult start(String itemKey, boolean pushRequested, String createdBy) {
        WorkbenchItem item = workbenchRepository.findByKey(itemKey);
        if (item == null) {
            return StartResult.error("待办不存在");
        }
        if (runRepository.findActiveByItemKey(itemKey).isPresent()) {
            return StartResult.error("该待办已有正在进行的修复");
        }
        String blocked = startBlockedReason(item);
        if (blocked != null) {
            return StartResult.error(blocked);
        }

        AgentSession session = sessionRepository.save(
                AgentSession.newRunning("workbench", SessionType.WORKFLOW));
        long sessionId = session.getId();
        String uuid = UUID.randomUUID().toString();
        session.setUuid(uuid);
        session.setProjectPaths(item.getProjectPath());
        sessionRepository.update(session);
        sessionMappingService.register(uuid, sessionId);

        boolean queued = runRepository.countExecuting() >= maxConcurrentRuns;
        WorkbenchFixRun run = WorkbenchFixRun.builder()
                .itemKey(itemKey)
                .sessionUuid(uuid)
                .sessionId(sessionId)
                .projectPath(item.getProjectPath())
                .status(queued ? WorkbenchFixRun.STATUS_QUEUED : WorkbenchFixRun.STATUS_RUNNING)
                .currentStage(null)
                .stageIndex(0)
                .iteration(1)
                .pushRequested(pushRequested && pushEnabled)
                .createdBy(createdBy)
                .build();
        runRepository.save(run);

        if (queued) {
            // 待办保持待处理，由排队中的运行行表达「排队中」；行上仍挂着运行 id 供跳转
            syncItemStatus(itemKey, WorkbenchItem.STATUS_NEW, run.getId());
            log.info("[WorkbenchFix] 在途已满（{}），runId={} 进入排队 item={}", maxConcurrentRuns, run.getId(), itemKey);
            return StartResult.ok(run);
        }

        syncItemStatus(itemKey, WorkbenchItem.STATUS_RUNNING, run.getId());

        log.info("[WorkbenchFix] 启动自动修复 runId={} item={} uuid={}", run.getId(), itemKey, uuid);
        runner.submit(run);
        return StartResult.ok(run);
    }

    /**
     * 排队排水：执行槽位有空缺时，把最早的 QUEUED 运行置为 RUNNING 并提交。
     * 触发点：启动、中止、任一运行终态落库（runner 回调）、重启恢复。
     */
    public synchronized void drain() {
        while (runRepository.countExecuting() < maxConcurrentRuns) {
            WorkbenchFixRun next = runRepository.findOldestQueued().orElse(null);
            if (next == null) {
                return;
            }
            WorkbenchItem item = workbenchRepository.findByKey(next.getItemKey());
            String blocked = item == null ? "待办不存在" : startBlockedReason(item);
            if (blocked != null) {
                // 排队期间待办已经关闭（已消失 / 已忽略 / 已完成）：这次修复没有对象了，直接结束，不动待办状态
                next.setStatus(WorkbenchFixRun.STATUS_ABORTED);
                next.setErrorMessage("排队期间待办已关闭，修复未执行：" + blocked);
                runRepository.save(next);
                if (next.getSessionId() != null) {
                    sessionRepository.updateStatus(next.getSessionId(), SessionStatus.ABORTED);
                }
                log.info("[WorkbenchFix] 排队排水：runId={} 的待办已关闭，修复未执行 item={}", next.getId(), next.getItemKey());
                continue;
            }
            next.setStatus(WorkbenchFixRun.STATUS_RUNNING);
            runRepository.save(next);
            syncItemStatus(next.getItemKey(), WorkbenchItem.STATUS_RUNNING, next.getId());
            log.info("[WorkbenchFix] 排队排水：runId={} 开始执行 item={}", next.getId(), next.getItemKey());
            runner.submit(next);
        }
    }

    /** 待办当前状态不能发起修复的原因（已完成 / 已忽略 / 已消失要先恢复为待处理）；可以发起时返回 null。 */
    static String startBlockedReason(WorkbenchItem item) {
        String status = item.getStatus() == null ? WorkbenchItem.STATUS_NEW : item.getStatus();
        return switch (status) {
            case WorkbenchItem.STATUS_DONE -> "已完成的待办不能再次发起修复，请先恢复为待处理";
            case WorkbenchItem.STATUS_IGNORED -> "待办已忽略，请先恢复为待处理";
            case WorkbenchItem.STATUS_VANISHED -> "待办已消失（最新一轮分析里已没有这个问题），请先恢复为待处理";
            default -> null;
        };
    }

    public record StartResult(boolean ok, String error, WorkbenchFixRun run) {
        public static StartResult ok(WorkbenchFixRun run) { return new StartResult(true, null, run); }
        public static StartResult error(String error) { return new StartResult(false, error, null); }
    }

    /** 确认方案并继续。 */
    public ConfirmOutcome confirm(long runId, String optionId, boolean pushRequested) {
        WorkbenchFixRun run = runRepository.findById(runId).orElse(null);
        if (run == null) {
            return ConfirmOutcome.error("运行不存在");
        }
        if (!WorkbenchFixRun.STATUS_WAITING_CONFIRM.equals(run.getStatus())) {
            return ConfirmOutcome.error("运行不在等待确认状态（当前：" + run.getStatus() + "）");
        }
        if (optionId == null || optionId.isBlank()) {
            return ConfirmOutcome.error("请选择方案");
        }
        run.setChosenOption(optionId);
        run.setPushRequested(pushRequested && pushEnabled);
        run.setStatus(WorkbenchFixRun.STATUS_RUNNING);
        // 方案已确认：跳过方案阶段，从 Spec 继续（重新提交的执行循环按 stageIndex 起步）
        run.setStageIndex(run.getStageIndex() + 1);
        runRepository.save(run);
        syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_RUNNING, run.getId());

        // 等待确认不占执行线程：确认时直接重新提交，runner 从当前阶段继续
        runner.submit(run);
        return ConfirmOutcome.ok(run);
    }

    /** 驳回方案：带上反馈重新生成方案，之后再次停下等确认。 */
    public ConfirmOutcome reject(long runId, String feedback) {
        WorkbenchFixRun run = runRepository.findById(runId).orElse(null);
        if (run == null) {
            return ConfirmOutcome.error("运行不存在");
        }
        if (!WorkbenchFixRun.STATUS_WAITING_CONFIRM.equals(run.getStatus())) {
            return ConfirmOutcome.error("运行不在等待确认状态（当前：" + run.getStatus() + "）");
        }
        run.setStatus(WorkbenchFixRun.STATUS_RUNNING);
        runRepository.save(run);
        syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_RUNNING, run.getId());
        if (run.getSessionId() != null) {
            events.rejectFeedback(run.getSessionId(), feedback == null ? "" : feedback);
        }

        runner.submit(run);
        return ConfirmOutcome.ok(run);
    }

    /** 中止运行：排队/等待确认的直接落 ABORTED；执行中的登记取消标记并结束子进程，由 runner 收尾。 */
    public boolean abort(long runId) {
        WorkbenchFixRun run = runRepository.findById(runId).orElse(null);
        if (run == null || !run.isActive()) {
            return false;
        }
        if (WorkbenchFixRun.STATUS_QUEUED.equals(run.getStatus())) {
            run.setStatus(WorkbenchFixRun.STATUS_ABORTED);
            runRepository.save(run);
            syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_NEW, run.getId());
            if (run.getSessionId() != null) {
                sessionRepository.updateStatus(run.getSessionId(), SessionStatus.ABORTED);
            }
            log.info("[WorkbenchFix] 已中止排队中的 runId={}", runId);
            drain();
            return true;
        }
        if (WorkbenchFixRun.STATUS_WAITING_CONFIRM.equals(run.getStatus())) {
            run.setStatus(WorkbenchFixRun.STATUS_ABORTED);
            runRepository.save(run);
            syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_NEW, run.getId());
            if (run.getSessionId() != null) {
                sessionRepository.updateStatus(run.getSessionId(), SessionStatus.ABORTED);
            }
            log.info("[WorkbenchFix] 已中止等待确认的 runId={}", runId);
            drain();
            return true;
        }
        cancelRegistry.requestCancel(runId);
        runner.killProcesses(runId);
        log.info("[WorkbenchFix] 已请求中止 runId={}", runId);
        return true;
    }

    /** 重启后（INTERRUPTED）或失败后（FAILED 且同迭代可重试）继续。 */
    public ConfirmOutcome resume(long runId) {
        WorkbenchFixRun run = runRepository.findById(runId).orElse(null);
        if (run == null) {
            return ConfirmOutcome.error("运行不存在");
        }
        if (!WorkbenchFixRun.STATUS_INTERRUPTED.equals(run.getStatus())
                && !WorkbenchFixRun.STATUS_FAILED.equals(run.getStatus())) {
            return ConfirmOutcome.error("运行不在可继续的状态（当前：" + run.getStatus() + "）");
        }
        if (run.getWorktreePath() != null
                && !java.nio.file.Files.isDirectory(java.nio.file.Path.of(run.getWorktreePath()))) {
            // 终态满保留期后工作区被 FixWorktreeJanitor 回收（分支保留）：没有现场可以原地继续了
            return ConfirmOutcome.error("这次修复的工作区已回收（终态满保留期后自动清理，分支 "
                    + run.getBranchName() + " 保留），不能原地继续，请重新发起修复");
        }
        run.setStatus(WorkbenchFixRun.STATUS_RUNNING);
        run.setErrorMessage(null);
        runRepository.save(run);
        syncItemStatus(run.getItemKey(), WorkbenchItem.STATUS_RUNNING, run.getId());
        runner.submit(run);
        return ConfirmOutcome.ok(run);
    }

    public record ConfirmOutcome(boolean ok, String error, WorkbenchFixRun run) {
        public static ConfirmOutcome ok(WorkbenchFixRun run) { return new ConfirmOutcome(true, null, run); }
        public static ConfirmOutcome error(String error) { return new ConfirmOutcome(false, error, null); }
    }

    // ──────────────────────────── 给 runner 用的通道 ────────────────────────────

    /** runner 结束时把待办状态同步回来。 */
    void syncItemStatus(String itemKey, String status, Long runId) {
        WorkbenchItem item = workbenchRepository.findByKey(itemKey);
        if (item == null) {
            return;
        }
        item.setStatus(status);
        if (runId != null) {
            item.setCurrentRunId(runId);
        }
        workbenchRepository.updateStatus(item.getId(), status, item.getCurrentRunId());
        // 2026-12-17 归一：待办状态变化回写源 issue（技术债看板与 Issues 两处同口径）
        statusMirror.onItemStatusChanged(itemKey, status);
    }
}
