package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 子代理运行时：主代理经 MCP 工具拆子任务——每个子代理一个独立 pi 会话（subagent-dev 清单、
 * 工作目录继承父会话）、continue 用同一个会话 ID 续跑、结果截断 8000 字符。
 */
@DisplayName("SubagentRuntime spawns child pi sessions per parent session")
class SubagentRuntimeTest {

    @TempDir
    Path dir;

    private final PiFlowClient pi = mock(PiFlowClient.class);
    private final SubagentRuntime runtime = new SubagentRuntime(pi);

    @Test
    @DisplayName("同步发起：子会话用 subagent-dev 清单与父会话工作目录，结论带回并带用量")
    void aSyncLaunchRunsAChildSessionAndReturnsItsSummary() {
        when(pi.workdirOf("p1")).thenReturn(dir);
        when(pi.run(eq(SubagentRuntime.FLOW), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("子代理的结论", List.of(), "agent_settled", false, null, 120L, 30L));

        Map<String, Object> out = runtime.launch("p1", "查一下这个类", "任务说明", false);

        assertThat(out).containsEntry("status", "completed").containsEntry("result", "子代理的结论")
                .containsEntry("tokens", 120L);
        assertThat(String.valueOf(out.get("agentId"))).isEqualTo("sa-1");
        verify(pi).run(eq(SubagentRuntime.FLOW), eq("p1-sub-1"), eq(dir), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("结果超过 8000 字符截断，提示完整转录在子会话记录里")
    void longResultsAreTruncatedAtEightThousandChars() {
        when(pi.workdirOf("p1")).thenReturn(dir);
        when(pi.run(eq(SubagentRuntime.FLOW), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("x".repeat(SubagentRuntime.MAX_RESULT_CHARS + 100),
                        List.of(), "agent_settled", false, null, 1L, 1L));

        Map<String, Object> out = runtime.launch("p1", "d", "p", false);

        String result = String.valueOf(out.get("result"));
        String suffix = "\n[已截断：完整转录在子会话记录里]";
        assertThat(result).startsWith("x".repeat(SubagentRuntime.MAX_RESULT_CHARS)).contains("已截断")
                .hasSize(SubagentRuntime.MAX_RESULT_CHARS + suffix.length());
    }

    @Test
    @DisplayName("继续一个已结束的子代理：同一个会话 ID 再跑一次（续跑不重放）")
    void continuingAFinishedChildReusesItsSessionId() {
        when(pi.workdirOf("p1")).thenReturn(dir);
        when(pi.run(eq(SubagentRuntime.FLOW), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("第一轮", List.of(), "agent_settled", false, null))
                .thenReturn(new PiFlowClient.PiResult("第二轮", List.of(), "agent_settled", false, null));

        runtime.launch("p1", "d", "p", false);
        Map<String, Object> out = runtime.continueTask("p1", "sa-1", "接着做");

        assertThat(out).containsEntry("result", "第二轮");
        // launch 与 continue 两次都是同一个会话 ID（续跑不重放）
        verify(pi, org.mockito.Mockito.times(2)).run(eq(SubagentRuntime.FLOW), eq("p1-sub-1"), eq(dir), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("父会话没有登记工作目录 / 没有这个子代理：返回错误而不崩")
    void missingWorkdirOrUnknownTaskIsAnErrorResult() {
        assertThat(runtime.launch("p-nowhere", "d", "p", false))
                .containsEntry("success", false).containsEntry("error", "这个会话没有登记工作目录，不能拆子任务");
        when(pi.workdirOf("p1")).thenReturn(dir);
        assertThat(runtime.output("p1", "sa-99", false)).containsEntry("success", false);
    }

    @Test
    @DisplayName("子代理清单：开发流工具，但不带子代理工具（嵌套委托禁掉）")
    void theSubagentManifestExcludesSubagentTools() {
        FlowToolManifest manifest = FlowToolManifest.forFlow(FlowToolManifest.SUBAGENT_DEV);
        assertThat(manifest.tools()).contains("write", "bash");
        assertThat(manifest.tools()).noneMatch(t -> t.contains("subagent_"));
        assertThat(manifest.guard()).isEqualTo(FlowToolManifest.Guard.WORKSPACE);
        // 主开发流的清单里有子代理工具
        assertThat(FlowToolManifest.forFlow(FlowToolManifest.WORKBENCH_DEV).tools())
                .contains("mcp__hisi_mcp_inproc__subagent_launch");
    }
}
