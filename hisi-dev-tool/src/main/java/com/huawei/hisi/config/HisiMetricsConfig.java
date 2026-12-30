package com.huawei.hisi.config;

import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.llmgateway.LlmGateway;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 2026-12-30 REL-5：把 KG 队列与 LLM 网关的运行态注册为 Micrometer 指标，
 * 供 {@code /actuator/metrics} 与 {@code /actuator/prometheus}（仅管理员可读）观察：
 * <ul>
 *   <li>{@code hisi_kg_queue_depth}：KG 队列排队任务数；{@code hisi_kg_queue_processing}：是否有任务执行中（0/1）；</li>
 *   <li>{@code hisi_llm_channel_inflight / queue / r429 / admitted}（按 channel 标签）：LLM 通道在途、排队、429 次数、准入次数。</li>
 * </ul>
 * 无 MeterRegistry（WebMvcTest 切片等）时静默跳过。
 */
@Component
public class HisiMetricsConfig {

    private static final Logger log = LoggerFactory.getLogger(HisiMetricsConfig.class);

    private final MeterRegistry registry;
    private final KgGenerationQueue kgQueue;
    private final LlmGateway llmGateway;

    public HisiMetricsConfig(ObjectProvider<MeterRegistry> registryProvider,
                             ObjectProvider<KgGenerationQueue> kgQueueProvider,
                             ObjectProvider<LlmGateway> llmGatewayProvider) {
        this.registry = registryProvider.getIfAvailable();
        this.kgQueue = kgQueueProvider.getIfAvailable();
        this.llmGateway = llmGatewayProvider.getIfAvailable();
    }

    @PostConstruct
    void register() {
        if (registry == null) {
            return;
        }
        if (kgQueue != null) {
            Gauge.builder("hisi.kg.queue.depth", kgQueue, KgGenerationQueue::getQueueSize)
                    .description("KG 队列排队任务数")
                    .register(registry);
            Gauge.builder("hisi.kg.queue.processing", kgQueue,
                            q -> q.getCurrentProcessing().isPresent() ? 1 : 0)
                    .description("KG 队列是否有任务执行中（0/1）")
                    .register(registry);
        }
        if (llmGateway != null) {
            try {
                for (String channel : llmGateway.status().keySet()) {
                    registerChannelGauge(channel, "hisi.llm.channel.inflight", "inflightUsed", "LLM 通道在途请求数");
                    registerChannelGauge(channel, "hisi.llm.channel.queue", "queueLength", "LLM 通道排队数");
                    registerChannelGauge(channel, "hisi.llm.channel.r429", "r429", "LLM 通道 429 累计次数");
                    registerChannelGauge(channel, "hisi.llm.channel.admitted", "admitted", "LLM 通道准入累计次数");
                }
            } catch (Exception e) {
                log.warn("[Metrics] LLM 通道指标注册失败（忽略）: {}", e.getMessage());
            }
        }
        log.info("[Metrics] 已注册 hisi 运行态指标（kgQueue={}, llmGateway={}）", kgQueue != null, llmGateway != null);
    }

    private void registerChannelGauge(String channel, String metric, String field, String description) {
        Gauge.builder(metric, llmGateway, g -> channelValue(g, channel, field))
                .tags(Tags.of("channel", channel))
                .description(description)
                .register(registry);
    }

    private static double channelValue(LlmGateway gateway, String channel, String field) {
        Map<String, Map<String, Object>> status = gateway.status();
        Map<String, Object> channelStatus = status.get(channel);
        if (channelStatus == null) {
            return Double.NaN;
        }
        Object value = channelStatus.get(field);
        return value instanceof Number n ? n.doubleValue() : Double.NaN;
    }
}
