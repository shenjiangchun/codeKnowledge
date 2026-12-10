package com.huawei.hisi.agentcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenCode 家族适配器（v7.0 M2.7）：参数差异表 + NDJSON 事件解析（夹具）。
 */
class OpenCodeFamilyAdapterTest {

    private final OpenCodeFamilyAdapter opencode =
            new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.OPENCODE, CommandRunner.inheriting());
    private final OpenCodeFamilyAdapter codearts =
            new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.CODEARTS, CommandRunner.inheriting());
    private final OpenCodeFamilyAdapter deveco =
            new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.DEVECO, CommandRunner.inheriting());

    @Test
    @DisplayName("参数差异表：opencode 有 --prompt 与 --dir；codearts 无 --dir；deveco 无 --prompt")
    void argumentDifferences() {
        CliRunRequest req = CliRunRequest.of("任务提示", Path.of("/tmp/x"), 10_000);
        List<String> oc = opencode.commandArgs(req);
        assertTrue(oc.contains("--prompt") && oc.contains("--dir"),
                "opencode: " + oc);
        List<String> ca = codearts.commandArgs(req);
        assertFalse(ca.contains("--dir"), "codearts 无 --dir: " + ca);
        assertTrue(ca.contains("--prompt"));
        List<String> dv = deveco.commandArgs(req);
        assertFalse(dv.contains("--prompt"), "deveco 无 --prompt: " + dv);
        assertTrue(dv.contains("--dir"));
    }

    @Test
    @DisplayName("NDJSON：run_result 文本为最终输出")
    void parsesRunResult() {
        CliRunResult result = opencode.parseEvents(List.of(
                "{\"type\":\"run_start\",\"run_id\":\"r1\"}",
                "{\"type\":\"text_delta\",\"text\":\"中间\"}",
                "{\"type\":\"run_result\",\"result\":\"最终结论\"}"), 100);
        assertTrue(result.ok());
        assertEquals("最终结论", result.output());
    }

    @Test
    @DisplayName("NDJSON：无 run_result 时拼接 text_delta；run_error 记错误")
    void parsesDeltasAndErrors() {
        CliRunResult deltas = opencode.parseEvents(List.of(
                "{\"type\":\"text_delta\",\"text\":\"A\"}",
                "{\"type\":\"text_delta\",\"text\":\"B\"}"), 100);
        assertTrue(deltas.ok());
        assertEquals("AB", deltas.output());

        CliRunResult error = opencode.parseEvents(List.of(
                "{\"type\":\"run_error\",\"error\":\"上下文超限\"}"), 100);
        assertFalse(error.ok());
        assertEquals("上下文超限", error.error());

        CliRunResult empty = opencode.parseEvents(List.of(
                "{\"type\":\"run_start\",\"run_id\":\"r1\"}"), 100);
        assertFalse(empty.ok());
        assertTrue(empty.error().contains("无有效结果"));
    }
}
