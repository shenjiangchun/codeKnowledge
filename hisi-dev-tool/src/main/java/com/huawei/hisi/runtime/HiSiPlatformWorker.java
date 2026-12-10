package com.huawei.hisi.runtime;

import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 平台内置运行时（v7.0 M2.10）：同一套 HiSi 链引擎部署在平台侧，归属 root。
 * 认领绑定本运行时的 agent 的排队任务 → HiSiChainEngine 跑全链（取证→方案→人工门→…→交付）。
 * 行为与成员本机运行时一致（排队/门/上报），成员机的差异只在 workdir 与安装形态（托盘/安装包挂起待内网）。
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
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "hisi-platform-worker");
                t.setDaemon(true);
                return t;
            });

    public HiSiPlatformWorker(RuntimeRepository repository, RuntimeProtocolService protocolService,
                              AgentRepository agentRepository, HiSiChainEngine engine) {
        this.repository = repository;
        this.protocolService = protocolService;
        this.agentRepository = agentRepository;
        this.engine = engine;
        executor.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
    }

    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            long runtimeId = platformRuntime();
            protocolService.heartbeat(runtimeId);
            for (RuntimeRepository.TaskRow task : repository.listQueued()) {
                if (task.agentId() == null) {
                    continue;
                }
                AgentRepository.Agent agent = agentRepository.findById(task.agentId()).orElse(null);
                if (agent == null || agent.runtimeId() == null || !agent.runtimeId().equals(runtimeId)) {
                    continue;
                }
                long now = System.currentTimeMillis();
                boolean won = repository.claim(task.id(), runtimeId, now / 1000,
                        (now + RuntimeProtocolService.CLAIM_LEASE_MS) / 1000);
                if (!won) {
                    continue;
                }
                RuntimeProtocolService.StartResult started = protocolService.start(
                        task.id(), now / 1000, runtimeId);
                if (started != RuntimeProtocolService.StartResult.OK) {
                    log.warn("[HiSiRuntime] start 失败 task={} result={}", task.id(), started);
                    continue;
                }
                log.info("[HiSiRuntime] 平台运行时认领任务 task={} issue={}", task.id(), task.issueId());
                engine.run(repository.findTaskById(task.id()).orElse(task));
            }
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 平台 worker 周期异常: {}", e.getMessage());
        }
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
        executor.shutdownNow();
    }
}
