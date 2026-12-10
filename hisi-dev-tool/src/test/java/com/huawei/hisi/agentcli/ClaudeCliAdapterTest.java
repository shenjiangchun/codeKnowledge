package com.huawei.hisi.agentcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * claude 适配器（v7.0 M2.7）：模型前缀映射 + 结果 JSON 解析（夹具）。
 */
class ClaudeCliAdapterTest {

    @Test
    @DisplayName("网关模型前缀：短名补 ByteDance-，已有前缀不改，空值原样")
    void modelPrefixMapping() {
        assertEquals("ByteDance-deepseek-v4-pro-cc",
                ClaudeCliAdapter.effectiveModel("deepseek-v4-pro-cc", "ByteDance-"));
        assertEquals("ByteDance-deepseek-v4-pro-cc",
                ClaudeCliAdapter.effectiveModel("ByteDance-deepseek-v4-pro-cc", "ByteDance-"));
        assertEquals("plain-model", ClaudeCliAdapter.effectiveModel("plain-model", ""));
        assertEquals(null, ClaudeCliAdapter.effectiveModel(null, "ByteDance-"));
    }

    @Test
    @DisplayName("结果解析：成功/is_error/无效输出")
    void resultParsing() {
        CliRunResult ok = ClaudeCliAdapter.fromResultJson(
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"ok\"}", 100, List.of());
        assertTrue(ok.ok());
        assertEquals("ok", ok.output());

        CliRunResult apiError = ClaudeCliAdapter.fromResultJson(
                "{\"type\":\"result\",\"is_error\":true,\"result\":\"API Error: 429 quota\"}", 100, List.of());
        assertFalse(apiError.ok());
        assertTrue(apiError.error().contains("429"));

        CliRunResult empty = ClaudeCliAdapter.fromResultJson(
                "{\"type\":\"result\",\"is_error\":false,\"result\":\"\"}", 100, List.of());
        assertFalse(empty.ok());
        assertTrue(empty.error().contains("无有效输出"));

        CliRunResult garbage = ClaudeCliAdapter.fromResultJson("not-json", 100, List.of());
        assertFalse(garbage.ok());
    }
}
