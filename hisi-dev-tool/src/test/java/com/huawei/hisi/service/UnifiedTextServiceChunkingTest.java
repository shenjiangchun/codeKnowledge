package com.huawei.hisi.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 输入预算分片（P1.3）回归测试：
 * chunkMethodsByInputBudget 的条目上限 / 字符上限 / 方法体截断 / 超大单方法独占；
 * hasExcessiveDuplication 重复率检测；buildBatchPrompt 的 body_cap 截断。
 * 参数来自真实场景 demo（2026-12-17）：≤15 条目且 ≤30k 字符安全区。
 */
class UnifiedTextServiceChunkingTest {

    private static Map<String, String> method(String name, int bodyChars) {
        Map<String, String> m = new HashMap<>();
        m.put("className", "com.demo.C" + name);
        m.put("methodName", name);
        m.put("signature", "void " + name + "()");
        m.put("comment", "无");
        m.put("methodBody", "x".repeat(bodyChars));
        return m;
    }

    private static List<Map<String, String>> methods(int n, int bodyChars) {
        List<Map<String, String>> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(method("m" + i, bodyChars));
        }
        return list;
    }

    @Test
    @DisplayName("条目上限:16 条 → 15+1 两块")
    void itemCapSplits() {
        List<List<Map<String, String>>> chunks =
                UnifiedTextService.chunkMethodsByInputBudget(methods(16, 50), 15, 30000, 2000);
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).hasSize(15);
        assertThat(chunks.get(1)).hasSize(1);
    }

    @Test
    @DisplayName("字符上限:大方法按字符预算拆块,顺序保持")
    void charCapSplits() {
        // 每条 ~2000 字符方法体 → 6 条即超 12000 字符预算
        List<List<Map<String, String>>> chunks =
                UnifiedTextService.chunkMethodsByInputBudget(methods(10, 2000), 15, 12000, 2000);
        assertThat(chunks.size()).isGreaterThan(1);
        List<String> order = new ArrayList<>();
        for (List<Map<String, String>> c : chunks) {
            for (Map<String, String> m : c) {
                order.add(m.get("methodName"));
            }
        }
        assertThat(order).containsExactly("m0", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9");
        // 每块字符不超预算（含头部开销，实际 block 估算 ≤ 12000）
        for (List<Map<String, String>> c : chunks) {
            int chars = 0;
            for (Map<String, String> m : c) {
                chars += UnifiedTextService.methodBlockChars(m, 2000);
            }
            assertThat(chars).isLessThanOrEqualTo(12000);
        }
    }

    @Test
    @DisplayName("方法体超 bodyCap 截断后计入预算,不因原文超长误拆")
    void bodyCapCountsTruncated() {
        // 3 条 5000 字符方法体、bodyCap 2000 → 预算 12000 时一块放得下（估算按截断后）
        List<List<Map<String, String>>> chunks =
                UnifiedTextService.chunkMethodsByInputBudget(methods(3, 5000), 15, 12000, 2000);
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0)).hasSize(3);
    }

    @Test
    @DisplayName("单方法截断后仍超预算 → 独占一块,不再无限拆分")
    void oversizedSingleGetsOwnChunk() {
        // 预算极小(2000 字符):每条方法都超 → 3 块,每块 1 条
        List<List<Map<String, String>>> chunks =
                UnifiedTextService.chunkMethodsByInputBudget(methods(3, 5000), 15, 2000, 2000);
        assertThat(chunks).hasSize(3);
        assertThat(chunks).allSatisfy(c -> assertThat(c).hasSize(1));
    }

    @Test
    @DisplayName("空输入返回空列表")
    void emptyInput() {
        assertThat(UnifiedTextService.chunkMethodsByInputBudget(List.of(), 15, 30000, 2000)).isEmpty();
    }

    @Test
    @DisplayName("重复率检测:低于阈值 false,高于阈值 true,空/单条 false")
    void duplicateDetection() {
        assertThat(UnifiedTextService.hasExcessiveDuplication(
                List.of("a", "b", "c", "d"), 0.3)).isFalse();
        assertThat(UnifiedTextService.hasExcessiveDuplication(
                List.of("a", "a", "a", "a", "b", "b"), 0.3)).isTrue(); // 重复 4/6=0.67
        assertThat(UnifiedTextService.hasExcessiveDuplication(List.of("a"), 0.3)).isFalse();
        assertThat(UnifiedTextService.hasExcessiveDuplication(List.of(), 0.3)).isFalse();
    }

    @Test
    @DisplayName("buildBatchPrompt 按 bodyCap 截断方法体")
    void promptBodyCap() {
        List<Map<String, String>> one = methods(1, 5000);
        String prompt = UnifiedTextService.buildBatchPrompt(one, "", 500);
        assertThat(prompt).contains("... (截断)");
        assertThat(prompt).doesNotContain("x".repeat(501));
    }

    @Test
    @DisplayName("truncateChars:超限截断,不超限原样,空安全")
    void truncateChars() {
        assertThat(UnifiedTextService.truncateChars("abcdef", 3)).isEqualTo("abc");
        assertThat(UnifiedTextService.truncateChars("abc", 5)).isEqualTo("abc");
        assertThat(UnifiedTextService.truncateChars(null, 5)).isEqualTo("");
        assertThat(UnifiedTextService.truncateChars("", 5)).isEqualTo("");
    }
}
