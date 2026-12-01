package com.huawei.hisi.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批量描述生成容错回归：cleanJsonResponse 救回夹带杂讯的 JSON、
 * extractDescriptions 严格计数、prompt 强约束存在、单批上限拆分逻辑。
 */
class UnifiedTextServiceBatchParseTest {

    private static final int N = 3;

    private static List<Map<String, String>> methods(int n) {
        List<Map<String, String>> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(Map.of("className", "C" + i, "methodName", "m" + i,
                    "signature", "s" + i, "comment", "", "methodBody", "{}"));
        }
        return list;
    }

    private static List<String> parse(String cleaned) {
        return UnifiedTextService.extractDescriptions(cleaned, N);
    }

    @Test
    @DisplayName("干净对象与裸数组都能解析")
    void cleanInputs() {
        assertThat(parse("{\"descriptions\": [\"a\", \"b\", \"c\"]}")).containsExactly("a", "b", "c");
        assertThat(parse("[\"a\", \"b\", \"c\"]")).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("markdown fence 包裹:清洗后解析")
    void markdownFence() {
        String resp = "```json\n{\"descriptions\": [\"a\", \"b\", \"c\"]}\n```";
        assertThat(parse(UnifiedTextService.cleanJsonResponse(resp))).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("前后夹带解释文字:截取 JSON 主体后解析")
    void proseAroundJson() {
        String resp = "好的，以下是方法描述：\n{\"descriptions\": [\"a\", \"b\", \"c\"]}\n希望对你有所帮助。";
        assertThat(parse(UnifiedTextService.cleanJsonResponse(resp))).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("裸数组夹带解释文字:截取数组主体")
    void proseAroundArray() {
        String resp = "结果为：\n[\"a\", \"b\", \"c\"]\n以上。";
        assertThat(parse(UnifiedTextService.cleanJsonResponse(resp))).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("行内 ```json 标记残留也能清洗")
    void inlineFenceMarker() {
        String resp = "```json {\"descriptions\": [\"a\", \"b\", \"c\"]} ```";
        assertThat(parse(UnifiedTextService.cleanJsonResponse(resp))).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("完全无法救回时返回非 null 文本,由 extractDescriptions 判失败")
    void garbageFallsThrough() {
        String garbage = "这不是 JSON,完全没有结构";
        assertThat(UnifiedTextService.cleanJsonResponse(garbage)).isEqualTo(garbage);
        assertThat(parse(UnifiedTextService.cleanJsonResponse(garbage))).isNull();
    }

    @Test
    @DisplayName("计数不匹配(多/少输出)判失败,不静默错位")
    void countMismatchFails() {
        assertThat(parse("{\"descriptions\": [\"a\", \"b\"]}")).isNull();      // 少
        assertThat(parse("{\"descriptions\": [\"a\", \"b\", \"c\", \"d\"]}")).isNull(); // 多
    }

    @Test
    @DisplayName("prompt 含严格输出契约:首尾字符约束 + 禁止 fence/解释")
    void promptHasStrictContract() {
        String prompt = UnifiedTextService.buildBatchPrompt(methods(N), "");
        assertThat(prompt).contains("第一个字符必须是 {").contains("最后一个字符必须是 }");
        assertThat(prompt).contains("禁止 markdown 代码块").contains("禁止任何解释");
        assertThat(prompt).contains("\"descriptions\" 数组长度必须 = " + N);
    }

    @Test
    @DisplayName("prompt 无 glossary 时不含术语段;有时包含术语内容")
    void promptGlossaryOptional() {
        assertThat(UnifiedTextService.buildBatchPrompt(methods(2), "")).doesNotContain("术语");
        assertThat(UnifiedTextService.buildBatchPrompt(methods(2), "术语:RPC=远程过程调用")).contains("术语");
    }
}
