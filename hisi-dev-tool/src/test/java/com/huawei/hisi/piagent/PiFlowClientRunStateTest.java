package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 底座上下文管理的第二层——pi 自带的会话压缩：底座把它的触发阈值显式配置好，
 * 运行中把压缩事件透给监听器，没拿到完整结论时把原因说清楚，而不是只留一句「未产出结果」。
 */
@DisplayName("pi agent base: session compaction wiring")
class PiFlowClientRunStateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path agentDir;

    @Test
    @DisplayName("压缩事件原样透给监听器；压缩失败的原因记在结果里")
    void compactionEventsReachTheListenerAndFailuresAreReported() {
        List<String> seen = new ArrayList<>();
        PiFlowClient.RunState state = new PiFlowClient.RunState(event -> seen.add(String.valueOf(event.get("type"))));

        state.accept(event("{\"type\":\"auto_compaction_start\",\"tokensBefore\":118000}"));
        state.accept(event("{\"type\":\"auto_compaction_end\",\"tokensBefore\":118000,\"tokensAfter\":42000}"));
        assertThat(seen).containsExactly("auto_compaction_start", "auto_compaction_end");
        assertThat(state.note()).isNull();

        state.accept(event("{\"type\":\"auto_compaction_end\",\"errorMessage\":\"summary truncated\",\"willRetry\":false}"));
        assertThat(state.note()).isEqualTo("pi 会话压缩失败：summary truncated");
    }

    @Test
    @DisplayName("最后一条回复被截断且没有正文：说明原因，并用之前的正文而不是空串")
    void aTruncatedFinalMessageIsExplained() {
        PiFlowClient.RunState state = new PiFlowClient.RunState(null);
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"{\\\"final_answer\\\":{}}\"}],\"stopReason\":\"toolUse\"}}"));
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"…\"}],\"stopReason\":\"length\"}}"));

        PiFlowClient.PiResult result = state.result(PiFlowClient.PiResult.SETTLED, false);
        assertThat(result.finalText()).isEqualTo("{\"final_answer\":{}}");
        assertThat(result.note()).contains("stop=length");
    }

    @Test
    @DisplayName("正常结束：结果里没有异常说明")
    void aCleanRunHasNoNote() {
        PiFlowClient.RunState state = new PiFlowClient.RunState(null);
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":\"结论\",\"stopReason\":\"stop\"}}"));

        assertThat(state.note()).isNull();
        assertThat(state.result(PiFlowClient.PiResult.SETTLED, false).finalText()).isEqualTo("结论");
    }

    @Test
    @DisplayName("中途一次模型调用出错、pi 自己重试后正常收尾：按最后一条算，不再报「模型调用失败」")
    void aModelErrorThatPiRetriedPastIsNotReported() {
        PiFlowClient.RunState state = new PiFlowClient.RunState(null);
        // 2026-12-21 真实栈：网关卡顿，一条助手消息 stopReason=error；pi 把它从上下文里拿掉后重试，下一条正常收尾
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"…\"}],"
                + "\"stopReason\":\"error\",\"errorMessage\":\"terminated: Body Timeout Error (UND_ERR_BODY_TIMEOUT)\"}}"));
        assertThat(state.note()).isEqualTo("模型调用失败：terminated: Body Timeout Error (UND_ERR_BODY_TIMEOUT)");

        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"final_answer\\\":{}}\",\"stopReason\":\"stop\"}}"));

        PiFlowClient.PiResult result = state.result(PiFlowClient.PiResult.SETTLED, false);
        assertThat(result.note()).isNull();
        assertThat(result.finalText()).isEqualTo("{\"final_answer\":{}}");
    }

    @Test
    @DisplayName("最后一条就是出错的那条（pi 没重试成功）：照旧报模型调用失败")
    void aFinalModelErrorIsStillReported() {
        PiFlowClient.RunState state = new PiFlowClient.RunState(null);
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":\"先前的正文\",\"stopReason\":\"toolUse\"}}"));
        state.accept(event("{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"content\":[],\"stopReason\":\"error\","
                + "\"errorMessage\":\"504 上游连接超时\"}}"));

        assertThat(state.note()).isEqualTo("模型调用失败：504 上游连接超时");
    }

    @Test
    @DisplayName("pi 的 settings.json：写入压缩阈值，文件里其它配置保留")
    void settingsJsonCarriesTheCompactionThresholdAndKeepsOtherSettings() throws Exception {
        Files.writeString(agentDir.resolve("settings.json"), "{\"quietStartup\":true,\"compaction\":{\"enabled\":false}}", StandardCharsets.UTF_8);
        PiAgentProperties.Context context = new PiAgentProperties.Context();
        context.setCompactionReserveTokens(32000);
        context.setCompactionKeepRecentTokens(20000);

        PiAgentInstaller.writeSettingsJson(agentDir, context, MAPPER);

        String written = Files.readString(agentDir.resolve("settings.json"));
        assertThat(written).contains("\"quietStartup\" : true").contains("\"reserveTokens\" : 32000")
                .contains("\"keepRecentTokens\" : 20000").contains("\"enabled\" : true");
    }

    @Test
    @DisplayName("stop=length 且思考耗尽输出上限（正文空）：准确指明思考与输出 token，不误导成输入占满")
    void reasoningExhaustedLengthNoteReportsActualUsage() {
        PiFlowClient.RunState state = new PiFlowClient.RunState(null);
        state.accept(event("""
                {"type":"message_end","message":{
                  "role":"assistant",
                  "content":[{"type":"thinking","thinking":"很长的思考"}],
                  "stopReason":"length",
                  "usage":{"input":2936,"output":16384,"reasoning":16384}
                }}
                """));

        String note = state.note();
        assertThat(note).contains("stop=length").contains("思考消耗 16384").contains("输入 2936").contains("maxTokens");
        assertThat(note).doesNotContain("输入占满了上下文窗口");
    }

    @Test
    @DisplayName("settings.json 联动模型探测能力：大输出模型自动提高 reserveTokens 为思考链留足空间")
    void settingsJsonScalesReserveWithModelCapabilities() throws Exception {
        PiAgentProperties.Context context = new PiAgentProperties.Context();
        context.setCompactionReserveTokens(32000);
        context.setCompactionKeepRecentTokens(20000);
        ModelCapabilityResolver.Capabilities cap = new ModelCapabilityResolver.Capabilities(1_000_000, 65_536, "pi-catalog");

        PiAgentInstaller.writeSettingsJson(agentDir, context, cap, MAPPER);

        String written = Files.readString(agentDir.resolve("settings.json"));
        assertThat(written).contains("\"reserveTokens\" : 65536").contains("\"keepRecentTokens\" : 20000");
    }

    private static Map<String, Object> event(String json) {
        try {
            return MAPPER.readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
