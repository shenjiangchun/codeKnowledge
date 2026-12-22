package com.huawei.hisi.agentbase;

import com.huawei.hisi.piagent.PiAgentInstaller;
import com.huawei.hisi.piagent.PiAgentProperties;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.ram.contract.SchemaValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReAct 会话装配：skill 按声明解析、契约不过自动修正、自由文本 agent 不做解析、
 * 首轮思考耗尽输出截断自动走修正轮自救。
 */
@DisplayName("ReActSession assembles agents from their declarations")
class ReActSessionTest {

    private final PiFlowClient pi = mock(PiFlowClient.class);
    private final PiAgentInstaller installer = mock(PiAgentInstaller.class);
    private final ReActSession session = new ReActSession(pi, installer, new SchemaValidator());

    {
        // 测试里不真同步 skill：目录名不存在的 skill 只会被跳过并告警
        when(installer.skillPath(anyString()))
                .thenAnswer(inv -> Path.of(System.getProperty("java.io.tmpdir"), inv.getArgument(0, String.class)));
    }

    private AgentRegistry.ReactAgent agent(String key) {
        return AgentRegistry.agent(key).orElseThrow();
    }

    @Test
    @DisplayName("契约输出：一次通过，不修正")
    void aContractCompliantOutputPassesOnce() {
        AgentRegistry.ReactAgent clarify = agent("ram-clarify");
        when(pi.run(eq("ram"), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(ok("{\"intent\":\"给列表加过滤\",\"project_paths\":[\"/p\"],\"acceptance_criteria\":[\"c\"]}"));

        ReActSession.Result result = session.run(clarify, "s1", Path.of("."), "系统", "用户", null, () -> false);

        assertThat(result.note()).isNull();
        assertThat(result.json()).containsEntry("intent", "给列表加过滤");
        verify(pi, times(1)).run(anyString(), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("契约不符：带着具体问题开新会话修正，修好为止")
    void aContractViolationIsRepaired() {
        AgentRegistry.ReactAgent clarify = agent("ram-clarify");
        when(pi.run(eq("ram"), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(ok("{\"intent\":\"x\"}"))
                .thenReturn(ok("{\"intent\":\"x\",\"project_paths\":[\"/p\"],\"acceptance_criteria\":[\"c\"]}"));

        ReActSession.Result result = session.run(clarify, "s1", Path.of("."), "系统", "用户", null, () -> false);

        assertThat(result.note()).isNull();
        assertThat(result.json()).containsKeys("intent", "project_paths", "acceptance_criteria");
        verify(pi, times(2)).run(anyString(), anyString(), any(), any(), any(), any(), any(), any());
        // 修正轮开的是新会话，且提示词带着具体问题与上一份输出
        verify(pi, times(1)).run(eq("ram"), eq("s1-fix1"), any(), any(), anyString(),
                org.mockito.ArgumentMatchers.contains("没有通过契约校验"), any(), any());
    }

    @Test
    @DisplayName("自由文本 agent：正文原样返回，不做 JSON 解析")
    void aFreeTextAgentReturnsRawText() {
        AgentRegistry.ReactAgent followup = agent("log-followup");
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(ok("这个异常来自连接池耗尽。"));

        ReActSession.Result result = session.run(followup, "s1", Path.of("."), "系统", "用户", null, () -> false);

        assertThat(result.text()).isEqualTo("这个异常来自连接池耗尽。");
        assertThat(result.json()).isNull();
    }

    @Test
    @DisplayName("模型报错（正文空、note 带原因）：把原因带出来")
    void aModelErrorIsSurfaced() {
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, "模型调用失败：401 Invalid token"));

        ReActSession.Result result = session.run(agent("ram-clarify"), "s1", Path.of("."), "系统", "用户", null, () -> false);

        assertThat(result.note()).contains("401 Invalid token");
    }

    @Test
    @DisplayName("首轮因 stop=length 截断且正文空（思考耗尽输出）：不早退，带任务上下文走修正轮自救并产出契约 JSON")
    void lengthTruncatedEmptyOutputIsRecoveredByRepairRound() {
        AgentRegistry.ReactAgent clarify = agent("ram-clarify");
        when(pi.run(eq("ram"), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false,
                        "模型最后一次回复没写完就被截断（stop=length，没有产出正文；思考消耗 16384 / 输出 16384 token，输入 2936 token），思考链耗尽了 maxTokens 输出上限"))
                .thenReturn(ok("{\"intent\":\"按条件过滤列表\",\"project_paths\":[\"/p\"],\"acceptance_criteria\":[\"筛选生效\"]}"));

        ReActSession.Result result = session.run(clarify, "s-len", Path.of("."), "系统", "User request: 给列表加过滤", null, () -> false);

        assertThat(result.note()).isNull();
        assertThat(result.json()).containsEntry("intent", "按条件过滤列表");
        verify(pi, times(2)).run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any());
        verify(pi, times(1)).run(eq("ram"), eq("s-len-fix1"), any(), any(), anyString(),
                org.mockito.ArgumentMatchers.contains("User request: 给列表加过滤"), any(), any());
    }

    @Test
    @DisplayName("首轮 stop=length 且修正轮仍无输出：保留原始 stop=length 诊断原因")
    void lengthTruncatedRepairAlsoEmptyPreservesOriginalNote() {
        AgentRegistry.ReactAgent clarify = agent("ram-clarify");
        String truncNote = "模型最后一次回复没写完就被截断（stop=length，没有产出正文）";
        when(pi.run(eq("ram"), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, truncNote))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, truncNote));

        ReActSession.Result result = session.run(clarify, "s-len2", Path.of("."), "系统", "User request: x", null, () -> false);

        assertThat(result.json()).isNull();
        assertThat(result.note()).contains("stop=length");
    }

    @Test
    @DisplayName("模型服务不可用：换候选模型重跑同一份提示词，事件带 model_fallback")
    void anUnavailableModelFallsBackToTheNextCandidate() {
        AgentRegistry.ReactAgent followup = agent("log-followup");
        when(pi.primaryModelId()).thenReturn("primary-model");
        PiAgentProperties.Fallback fallback = new PiAgentProperties.Fallback();
        fallback.setModels(List.of("fallback-model"));
        when(pi.fallbackConfig()).thenReturn(fallback);
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, "模型调用失败：504 上游连接超时"));
        when(pi.runWithModel(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(ok("回退模型给出的结论"));

        List<Map<String, Object>> events = new ArrayList<>();
        ReActSession.Result result = session.run(followup, "s1", Path.of("."), "系统", "用户", events::add, () -> false);

        assertThat(result.text()).isEqualTo("回退模型给出的结论");
        assertThat(events).anyMatch(e -> "model_fallback".equals(e.get("type")));
        verify(pi, times(1)).run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any());
        verify(pi, times(1)).runWithModel(anyString(), eq("s1-fb1"), any(), any(), anyString(), anyString(), any(), any(),
                eq("fallback-model"));
    }

    @Test
    @DisplayName("结论性失败（内容拒绝）不触发回退：直接带出原因")
    void aConclusiveFailureDoesNotFallBack() {
        when(pi.primaryModelId()).thenReturn("primary-model");
        PiAgentProperties.Fallback fallback = new PiAgentProperties.Fallback();
        fallback.setModels(List.of("fallback-model"));
        when(pi.fallbackConfig()).thenReturn(fallback);
        when(pi.run(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new PiFlowClient.PiResult("", List.of(), "agent_settled", false, "模型调用失败：refusal: content policy"));

        ReActSession.Result result = session.run(agent("log-followup"), "s1", Path.of("."), "系统", "用户", null, () -> false);

        assertThat(result.note()).contains("refusal");
        verify(pi, never()).runWithModel(anyString(), anyString(), any(), any(), anyString(), anyString(), any(), any(), any());
    }

    private static PiFlowClient.PiResult ok(String text) {
        return new PiFlowClient.PiResult(text, List.of(), "agent_settled", false, null);
    }
}
