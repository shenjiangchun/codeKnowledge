package com.huawei.hisi.llmgateway;

/**
 * 一次网关调用的事实（观测用）。通道名即上游账号通道；不携带任何凭据。
 */
public record LlmRequest(String channel, String purpose, String model, boolean batch, long timeoutMs) {

    public static LlmRequest of(String channel, String purpose, String model) {
        return new LlmRequest(channel, purpose, model, false, 0);
    }

    public static LlmRequest batch(String channel, String purpose, String model) {
        return new LlmRequest(channel, purpose, model, true, 0);
    }
}
