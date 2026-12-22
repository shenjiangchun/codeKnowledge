package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型错误分类：什么算「换模型/重试有救」，什么算「结论性问题」。
 * 分类错了的代价不对称——误判成不可用只是多跑一次候选，误判成结论性会丢掉一次本可救回的运行。
 */
@DisplayName("ModelErrorClassifier decides what is retryable")
class ModelErrorClassifierTest {

    private static PiFlowClient.PiResult settled(String note, boolean timedOut) {
        return new PiFlowClient.PiResult("", List.of(), "agent_settled", timedOut, note);
    }

    @Test
    @DisplayName("服务不可用类全算可重试：鉴权/额度/限流/5xx/网络/超时/停顿")
    void serviceUnavailabilityIsRetryable() {
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：401 Invalid token", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：402 quota exceeded", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：429 Too Many Requests", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：500 internal server error", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：504 {\"type\":\"error\",\"error\":{\"type\":\"timeout_error\",\"message\":\"上游连接超时\"}}", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：terminated: Body Timeout Error (UND_ERR_BODY_TIMEOUT)", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：ECONNREFUSED 127.0.0.1:8888", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled("模型停顿超时：两次输出之间空闲 200 秒（空闲档 180 秒）", false))).isTrue();
        assertThat(ModelErrorClassifier.unavailable(settled(null, true))).isTrue();
    }

    @Test
    @DisplayName("结论性问题不算可重试：拒绝/上下文超限/思考档位 1210/长度截断/压缩失败/取消")
    void conclusiveFailuresAreNotRetryable() {
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：refusal: content policy", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(settled("模型调用失败：context window exceeded", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(
                settled("模型调用失败：400 {\"error\":{\"type\":\"1210\",\"message\":\"该模型始终思考，不支持关闭思考\"}}", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(settled("模型最后一次回复没写完就被截断（stop=length，没有产出正文）", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(settled("pi 会话压缩失败：summary truncated", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(settled("pi 会话以 stopReason=error 结束，没有产出完整结论", false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(settled(null, false))).isFalse();
        assertThat(ModelErrorClassifier.unavailable(null)).isFalse();
    }
}
