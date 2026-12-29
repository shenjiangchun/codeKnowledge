package com.huawei.hisi.llmgateway;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 进程内统一 LLM 出口：所有对外模型调用（含 pi 代理路径）经此准入。
 *
 * <p>职责边界（审查结论）：网关只做准入与 429 观测，<b>不自己重试</b>——
 * invoker 抛出 429 时记录冷却后原样重抛，由各调用方自己的重试循环（含
 * Retry-After 退避）决定下一步。否则两层重试相乘。
 */
@Component
public class LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmGatewayProperties properties;
    private final Map<String, ChannelLimiter> limiters;
    private final LlmCallRecorder recorder;

    /** 单测/非 Spring 场景：各通道自持令牌补充线程。 */
    public LlmGateway(LlmGatewayProperties properties, LlmCallRecorder recorder) {
        this(properties, recorder, null);
    }

    /** 2026-12-29 统一线程池管理：令牌补充用共享 Spring 托管调度池。 */
    @Autowired
    public LlmGateway(LlmGatewayProperties properties, LlmCallRecorder recorder,
                      org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler sharedScheduler) {
        this.properties = properties;
        this.recorder = recorder;
        Map<String, ChannelLimiter> built = new LinkedHashMap<>();
        // sharedScheduler 为空（单测/非 Spring 场景）时各桶自持补充线程
        java.util.concurrent.ScheduledExecutorService shared = sharedScheduler == null
                ? null : sharedScheduler.getScheduledExecutor();
        properties.getChannels().forEach((name, cfg) -> built.put(name, new ChannelLimiter(name, cfg, shared)));
        this.limiters = Map.copyOf(built);
    }

    /**
     * 带准入的调用。
     *
     * @param req     通道与调用属性
     * @param invoker 实际的 HTTP 调用（只包单次 exchange，见各出口改造）
     * @throws RuntimeException 调用方异常原样重抛
     */
    public <T> T call(LlmRequest req, Supplier<T> invoker) {
        long budgetMs = req.timeoutMs() > 0 ? req.timeoutMs() : properties.getAdmissionBudgetMs();
        long deadline = System.currentTimeMillis() + budgetMs;

        ChannelLimiter limiter = limiters.get(req.channel());
        long queueStart = System.currentTimeMillis();
        ChannelLimiter.Permit permit = null;
        if (limiter == null) {
            log.warn("[LlmGateway] 未注册的通道 {}，跳过准入直连（请补 llm.gateway.channels 配置）", req.channel());
        } else {
            permit = limiter.acquire(deadline, req.batch());
        }
        long queueWaitMs = System.currentTimeMillis() - queueStart;

        long start = System.currentTimeMillis();
        try {
            T result = invoker.get();
            if (limiter != null) {
                limiter.onSuccess();
            }
            recorder.record(LlmCallRecord.ok(req, System.currentTimeMillis() - start, queueWaitMs));
            return result;
        } catch (RuntimeException e) {
            if (limiter != null && is429(e)) {
                limiter.on429();
                recorder.record(LlmCallRecord.error(req, 429, System.currentTimeMillis() - start, queueWaitMs, code(e)));
            } else {
                recorder.record(LlmCallRecord.error(req, statusOf(e), System.currentTimeMillis() - start, queueWaitMs, code(e)));
            }
            throw e;
        } finally {
            if (permit != null) {
                permit.close();
            }
        }
    }

    public Map<String, Map<String, Object>> status() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        limiters.forEach((name, l) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("maxInflight", l.maxInflight());
            m.put("inflightUsed", l.inflightUsed());
            m.put("queueLength", l.queueLength());
            m.put("cooldownRemainingMs", l.cooldownRemainingMillis());
            m.put("r429", l.r429Count());
            m.put("admitted", l.admittedCount());
            out.put(name, m);
        });
        return out;
    }

    static boolean is429(Throwable t) {
        return t instanceof RestClientResponseException r && r.getStatusCode().value() == 429;
    }

    @PreDestroy
    void shutdown() {
        limiters.values().forEach(ChannelLimiter::shutdown);
    }

    private static int statusOf(Throwable t) {
        if (t instanceof RestClientResponseException r) return r.getStatusCode().value();
        return -1;
    }

    private static String code(Throwable t) {
        if (t instanceof RestClientResponseException r) {
            return r.getClass().getSimpleName();
        }
        return t.getClass().getSimpleName();
    }
}
