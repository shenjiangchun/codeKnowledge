package com.huawei.hisi.runtime;

import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 平台内置运行时（v7.0 M2.10）：同一套 HiSi 链引擎部署在平台侧，归属 root。
 * 认领绑定本运行时的 agent 的排队任务 → HiSiChainEngine 跑全链（取证→方案→人工门→…→交付）。
 * 行为与成员本机运行时一致（排队/门/上报），成员机的差异只在 workdir 与安装形态（托盘/安装包挂起待内网）。
 *
 * <p>2026-12-15：执行位置留空的智能体也归平台执行（界面上写的就是「不选 = 平台内置」，之前这些任务永远排队）；
 * 心跳和任务执行分开——带工具的开发一步要几十分钟，以前任务在心跳线程里跑，跑久了平台运行时会被判离线、后面的任务也只能干等；
 * 平台同时跑的任务数有上限（{@code hisi-runtime.max-parallel}，默认 2），满了就留给下一轮，不占着认领租约干等。
 */
@Slf4j
@Component
public class HiSiPlatformWorker {

    public static final String PLATFORM_RUNTIME_NAME = "platform-builtin";

    private final RuntimeRepository repository;
    private final RuntimeProtocolService protocolService;
    private final AgentRepository agentRepository;
    private final HiSiChainEngine engine;
    @Value("${hisi-runtime.enabled:true}")
    private boolean enabled;

    private volatile Long platformRuntimeId;
    /** 本次进程是否已经收尾过「重启前留在运行中的任务」；只做一次，必须在本进程认领任何任务之前。 */
    private volatile boolean recovered;
    /** tick 计数：每 {@link #RECONCILE_EVERY_TICKS} 轮做一次 issue 状态对账（5 秒一轮 → 约一分钟）。 */
    private long ticks;
    static final int RECONCILE_EVERY_TICKS = 12;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "hisi-platform-worker");
                t.setDaemon(true);
                return t;
            });
    private final ExecutorService runners;
    private final Semaphore slots;

    public HiSiPlatformWorker(RuntimeRepository repository, RuntimeProtocolService protocolService,
                              AgentRepository agentRepository, HiSiChainEngine engine,
                              @Value("${hisi-runtime.max-parallel:2}") int maxParallel) {
        this.repository = repository;
        this.protocolService = protocolService;
        this.agentRepository = agentRepository;
        this.engine = engine;
        int parallel = Math.max(1, maxParallel);
        this.runners = Executors.newFixedThreadPool(parallel, r -> {
            Thread t = new Thread(r, "hisi-platform-task");
            t.setDaemon(true);
            return t;
        });
        this.slots = new Semaphore(parallel);
        scheduler.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
    }

    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            long runtimeId = platformRuntime();
            protocolService.heartbeat(runtimeId);
            if (!recovered) {
                recovered = true;
                recoverInterrupted(runtimeId);
                reconcileIssueStatus();
            }
            // issue 状态对账每分钟一次：智能体转成「进行中」的 issue，运行不在了（外部上报失败、清扫器判失败）却没人退回的
            if (++ticks % RECONCILE_EVERY_TICKS == 0) {
                reconcileIssueStatus();
            }
            for (RuntimeRepository.TaskRow task : repository.listQueued()) {
                if (task.agentId() == null) {
                    continue;
                }
                AgentRepository.Agent agent = agentRepository.findById(task.agentId()).orElse(null);
                if (agent == null || !runsHere(agent, runtimeId)) {
                    continue;
                }
                // 平台手上的活满了：剩下的留给下一轮，不占着认领租约干等
                if (!slots.tryAcquire()) {
                    break;
                }
                RuntimeRepository.TaskRow claimed = claimAndStart(task.id(), runtimeId);
                if (claimed == null) {
                    slots.release();
                    continue;
                }
                log.info("[HiSiRuntime] 平台运行时认领任务 task={} issue={}", task.id(), task.issueId());
                runners.submit(() -> {
                    try {
                        engine.run(claimed);
                    } catch (Exception e) {
                        log.error("[HiSiRuntime] 平台任务异常 task={}", claimed.id(), e);
                        protocolService.fail(claimed.id(), "现场不可恢复：" + e.getMessage());
                    } finally {
                        slots.release();
                    }
                });
            }
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 平台 worker 周期异常: {}", e.getMessage());
        }
    }

    /**
     * 平台重启后的收尾：重启前正在本平台跑的任务，执行线程已经不在了，状态却还停在「运行中」——
     * 2026-12-19 真机：任务在回归阶段遇到后端重启，之后一直显示「回归 85%」，取消也只是置了个没人读的取消位。
     * 这里直接判失败并写明原因，成员可以在任务卡片上重试（链引擎从现场机位续跑）。
     * 只收本平台运行时的任务：成员本机运行时的任务走「离线宽限期」那套逻辑，不在这里动。
     * 平台与库是一对一部署（SQLite），所以重启后本运行时名下的运行中任务一定没有线程在跑。
     */
    void recoverInterrupted(long runtimeId) {
        for (RuntimeRepository.TaskRow task : repository.listRunning()) {
            if (task.runtimeId() == null || task.runtimeId() != runtimeId) {
                continue;
            }
            if (protocolService.fail(task.id(), RESTART_INTERRUPTED)) {
                log.warn("[HiSiRuntime] 平台重启前的任务收尾为失败 task={} issue={}（可重试）", task.id(), task.issueId());
            }
        }
    }

    /** 重启收尾写进任务失败原因的话。 */
    static final String RESTART_INTERRUPTED = "平台重启，任务中断（可重试）";

    private void reconcileIssueStatus() {
        if (engine == null) {
            return;
        }
        try {
            engine.reconcileIssueStatus();
        } catch (Exception e) {
            log.warn("[HiSiRuntime] issue 状态对账异常: {}", e.getMessage());
        }
    }

    /** 这个智能体的任务归不归平台跑：执行位置留空，或选的就是平台内置运行时；选了别的运行时的不抢。 */
    static boolean runsHere(AgentRepository.Agent agent, long platformRuntimeId) {
        return agent.runtimeId() == null || agent.runtimeId() == platformRuntimeId;
    }

    /** 认领并启动一个排队任务；没抢到或启动不成功返回 null。 */
    private RuntimeRepository.TaskRow claimAndStart(Long taskId, long runtimeId) {
        long now = System.currentTimeMillis();
        boolean won = repository.claim(taskId, runtimeId, now / 1000,
                (now + RuntimeProtocolService.CLAIM_LEASE_MS) / 1000);
        if (!won) {
            return null;
        }
        RuntimeProtocolService.StartResult started = protocolService.start(taskId, now / 1000, runtimeId);
        if (started != RuntimeProtocolService.StartResult.OK) {
            log.warn("[HiSiRuntime] start 失败 task={} result={}", taskId, started);
            return null;
        }
        return repository.findTaskById(taskId).orElse(null);
    }

    /** 平台运行时登记（幂等：同名复用一行；注册即自动登记，自检自愈由 PiAgentInstaller 承担）。 */
    private synchronized long platformRuntime() {
        if (platformRuntimeId != null) {
            return platformRuntimeId;
        }
        platformRuntimeId = repository.findRuntimeByName(PLATFORM_RUNTIME_NAME)
                .map(RuntimeRepository.RuntimeRow::id)
                .orElseGet(() -> protocolService.register("root", PLATFORM_RUNTIME_NAME, "7.0.0", "platform").runtimeId());
        return platformRuntimeId;
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        runners.shutdownNow();
    }
}
