package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 独立审阅模型：approve / deny / 审阅失败（null=按 deny 走人工）。审阅调用的模型用配置的
 * review-model-id，空则用主模型。
 */
@DisplayName("ToolReviewer decides blocked tool calls with an isolated one-shot")
class ToolReviewerTest {

    private final PiFlowClient pi = mock(PiFlowClient.class);
    private final PiAgentInstaller installer = mock(PiAgentInstaller.class);
    private final PiAgentProperties properties = new PiAgentProperties();

    private ToolReviewer reviewer() {
        when(installer.agentDir()).thenReturn(Path.of(System.getProperty("java.io.tmpdir")));
        return new ToolReviewer(pi, installer, properties);
    }

    @Test
    @DisplayName("审阅说允许：approve")
    void anApproveDecisionIsReturned() {
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("{\"decision\":\"approve\",\"reason\":\"常规构建命令\"}",
                        List.of(), "agent_settled", false, null));

        assertThat(reviewer().review("s1", "bash", "mvn test")).isEqualTo("approve");
    }

    @Test
    @DisplayName("审阅说拒绝：deny")
    void aDenyDecisionIsReturned() {
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("{\"decision\":\"deny\",\"reason\":\"删除生产数据\"}",
                        List.of(), "agent_settled", false, null));

        assertThat(reviewer().review("s1", "bash", "rm -rf /data")).isEqualTo("deny");
    }

    @Test
    @DisplayName("审阅没产出 / 不是 JSON：null（按 deny 走人工，不给模型放权）")
    void aBrokenReviewFallsBackToHuman() {
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("我想想……", List.of(), "agent_settled", false, null));

        assertThat(reviewer().review("s1", "bash", "x")).isNull();
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, "模型调用失败：429"));
        assertThat(reviewer().review("s1", "bash", "x")).isNull();
    }

    @Test
    @DisplayName("配了 review-model-id 时用指定模型审阅")
    void aConfiguredReviewModelIsUsed() {
        properties.getToolPermission().setReviewModelId("review-model");
        when(pi.runWithModel(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("{\"decision\":\"deny\",\"reason\":\"x\"}",
                        List.of(), "agent_settled", false, null));

        assertThat(reviewer().review("s1", "write", "{\"path\":\"x\"}")).isEqualTo("deny");
    }
}
