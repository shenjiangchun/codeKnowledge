package com.huawei.hisi.llmgateway;

/**
 * 一次 LLM 调用的落库记录。token 字段在解析打通前为 null，绝不记 0（避免污染统计）。
 */
public record LlmCallRecord(String channel, String model, String purpose,
                            String status, int httpStatus,
                            long latencyMs, long queueWaitMs, String errorCode) {

    public static LlmCallRecord ok(LlmRequest req, long latencyMs, long queueWaitMs) {
        return new LlmCallRecord(req.channel(), req.model(), req.purpose(),
                "OK", 200, latencyMs, queueWaitMs, null);
    }

    public static LlmCallRecord error(LlmRequest req, int httpStatus, long latencyMs,
                                      long queueWaitMs, String errorCode) {
        return new LlmCallRecord(req.channel(), req.model(), req.purpose(),
                httpStatus == 429 ? "RATE_LIMITED" : "ERROR", httpStatus, latencyMs, queueWaitMs, errorCode);
    }
}
