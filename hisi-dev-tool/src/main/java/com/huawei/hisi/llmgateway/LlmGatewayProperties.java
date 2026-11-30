package com.huawei.hisi.llmgateway;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 进程内 LLM 网关配置（前缀 {@code llm.gateway}）。
 *
 * <p>通道按「上游账号」定义，不是按 Java 类：共用同一上游密钥的调用方必须落进
 * 同一个通道，否则各自独立的限流器管同一个账户配额（智谱 1302 是账户级在途并发限制）。
 *
 * <p>默认通道映射：
 * <ul>
 *   <li>{@code glm-text} — {@code text-model.*}（open.bigmodel.cn，GLM）</li>
 *   <li>{@code siliconflow-embedding} — {@code embedding.*}</li>
 *   <li>{@code gw-claude} — {@code anthropic.*}（DeepseekJsonClient 与 pi 子进程共用）</li>
 *   <li>{@code dmxapi} — {@code hisi.apm.diagnose.llm.*}</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "llm.gateway")
public class LlmGatewayProperties {

    /** 代理开关：关闭时 pi 直接连上游（回退用）。 */
    private boolean proxyEnabled = true;

    /** 准入预算：冷却+RPM+在途三段等待的合计上限（毫秒）。 */
    private long admissionBudgetMs = 120_000;

    private Map<String, Channel> channels = new LinkedHashMap<>();

    public LlmGatewayProperties() {
        channels.put("glm-text", new Channel(4, 3.0, 5));
        channels.put("siliconflow-embedding", new Channel(8, 5.0, 10));
        channels.put("gw-claude", new Channel(6, 3.0, 6));
        channels.put("dmxapi", new Channel(2, 1.0, 2));
    }

    public boolean isProxyEnabled() {
        return proxyEnabled;
    }

    public void setProxyEnabled(boolean proxyEnabled) {
        this.proxyEnabled = proxyEnabled;
    }

    public long getAdmissionBudgetMs() {
        return admissionBudgetMs;
    }

    public void setAdmissionBudgetMs(long admissionBudgetMs) {
        this.admissionBudgetMs = admissionBudgetMs;
    }

    public Map<String, Channel> getChannels() {
        return channels;
    }

    public void setChannels(Map<String, Channel> channels) {
        this.channels = channels == null ? new LinkedHashMap<>() : channels;
    }

    public Channel channel(String name) {
        return channels.get(name);
    }

    /** 单通道配置。 */
    public static class Channel {

        /** 在途并发上限（智谱 1302 的真实口径）。 */
        private int maxInflight = 4;

        /** RPM（复用 TokenBucketRateLimiter，令牌取到即消耗）。 */
        private double rpm = 3.0;

        /** RPM 突发容量。 */
        private int burst = 5;

        /** 429 冷却起始秒数（指数退避基数）。 */
        private long cooldownBaseSeconds = 20;

        /** 429 冷却上限秒数。 */
        private long cooldownMaxSeconds = 120;

        /** 给交互流量保留的在途名额（批量车道 = maxInflight - interactiveReserve）。 */
        private int interactiveReserve = 2;

        public Channel() {
        }

        public Channel(int maxInflight, double rpm, int burst) {
            this.maxInflight = maxInflight;
            this.rpm = rpm;
            this.burst = burst;
        }

        public int getMaxInflight() {
            return maxInflight;
        }

        public void setMaxInflight(int maxInflight) {
            this.maxInflight = maxInflight;
        }

        public double getRpm() {
            return rpm;
        }

        public void setRpm(double rpm) {
            this.rpm = rpm;
        }

        public int getBurst() {
            return burst;
        }

        public void setBurst(int burst) {
            this.burst = burst;
        }

        public long getCooldownBaseSeconds() {
            return cooldownBaseSeconds;
        }

        public void setCooldownBaseSeconds(long cooldownBaseSeconds) {
            this.cooldownBaseSeconds = cooldownBaseSeconds;
        }

        public long getCooldownMaxSeconds() {
            return cooldownMaxSeconds;
        }

        public void setCooldownMaxSeconds(long cooldownMaxSeconds) {
            this.cooldownMaxSeconds = cooldownMaxSeconds;
        }

        public int getInteractiveReserve() {
            return interactiveReserve;
        }

        public void setInteractiveReserve(int interactiveReserve) {
            this.interactiveReserve = interactiveReserve;
        }
    }
}
