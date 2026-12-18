package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归建议按主题归并。只断言确定性的行为：什么时候调模型、什么情况下保留原清单、结果怎么拼；不断言模型文字。
 */
@DisplayName("合入分析：回归建议按主题归并")
class SuggestionConsolidatorTest {

    /** 记录调用次数和最后一次的提示词；要回什么由测试指定 */
    static class FakeLlm implements AgentLlmClient {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<String> lastPrompt = new AtomicReference<>();
        Map<String, Object> answer = Map.of();
        RuntimeException failure;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
            return "";
        }

        @Override
        public Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
            calls.incrementAndGet();
            lastPrompt.set(userPrompt);
            if (failure != null) {
                throw failure;
            }
            return answer;
        }
    }

    /** 6 对「说的是同一件事、措辞不同」的建议，模拟各批分别写出来的样子 */
    static List<String> twelveSuggestions() {
        List<String> out = new ArrayList<>();
        String[][] pairs = {
                {"回归 /api/orders 创建订单：金额为负数时应返回 400", "创建订单接口 /api/orders 要补一条回归：金额为负数返回 400"},
                {"回归 /api/orders/cancel 取消订单：已发货的订单不能取消", "取消订单 /api/orders/cancel：已发货时取消应被拒绝，需要回归"},
                {"回归 /api/payments/refund 退款：退款金额超过原订单金额时拒绝", "退款接口 /api/payments/refund 的回归：金额超过原订单要拒绝"},
                {"回归 /api/stocks/deduct 扣库存：库存不足时返回 409", "扣库存 /api/stocks/deduct：库存不足返回 409 的回归"},
                {"回归 /api/coupons/apply 用券：过期券不能使用", "用券接口 /api/coupons/apply：过期券要拒绝使用，需要回归"},
                {"回归 /api/users/avatar 上传头像：超过 5MB 的文件要拒绝", "上传头像 /api/users/avatar：大于 5MB 返回 413 的回归"},
        };
        for (String[] pair : pairs) {
            out.add(pair[0]);
            out.add(pair[1]);
        }
        return out;
    }

    /** 模型归并后的样子：每对留一条（这里直接取每对的第一条），分两个主题 */
    static Map<String, Object> mergedAnswer() {
        List<String> all = twelveSuggestions();
        return Map.of("topics", List.of(
                Map.of("topic", "订单与支付", "suggestions", List.of(all.get(0), all.get(2), all.get(4))),
                Map.of("topic", "库存与优惠", "suggestions", List.of(all.get(6), all.get(8), all.get(10)))));
    }

    @Test
    @DisplayName("不到 10 条不调模型，清单原样保留")
    void tooFewSuggestions() {
        FakeLlm llm = new FakeLlm();

        SuggestionConsolidator.Result r = new SuggestionConsolidator(llm).consolidate(List.of("a", "b", "c"));

        assertThat(llm.calls.get()).isZero();
        assertThat(r.applied()).isFalse();
        assertThat(r.merged()).containsExactly("a", "b", "c");
        assertThat(r.before()).isNull();
        assertThat(r.note()).contains("条数不到 10 条");
    }

    @Test
    @DisplayName("模型按主题归并成功：结果用归并后的清单，归并前的清单留档，提示词里带着全部建议")
    void mergedByTopic() {
        FakeLlm llm = new FakeLlm();
        llm.answer = mergedAnswer();
        List<String> before = twelveSuggestions();

        SuggestionConsolidator.Result r = new SuggestionConsolidator(llm).consolidate(before);

        assertThat(llm.calls.get()).isEqualTo(1);
        assertThat(llm.lastPrompt.get()).startsWith("共 12 条建议：\n1. ");
        assertThat(llm.lastPrompt.get()).contains("12. " + before.get(11));
        assertThat(r.applied()).isTrue();
        assertThat(r.topics()).extracting(TestScopeResult.SuggestionTopic::getTopic).containsExactly("订单与支付", "库存与优惠");
        assertThat(r.merged()).hasSize(6).startsWith(before.get(0));
        assertThat(r.before()).isEqualTo(before);
        assertThat(r.note()).isEqualTo("已由模型按主题归并：12 条 → 6 条（2 个主题）");
    }

    @Test
    @DisplayName("模型合出来的条数没有减少：保留原清单")
    void notFewerKeepsOriginal() {
        FakeLlm llm = new FakeLlm();
        List<String> same = twelveSuggestions();
        llm.answer = Map.of("topics", List.of(Map.of("topic", "全部", "suggestions", same)));

        SuggestionConsolidator.Result r = new SuggestionConsolidator(llm).consolidate(twelveSuggestions());

        assertThat(r.applied()).isFalse();
        assertThat(r.merged()).isEqualTo(same);
        assertThat(r.topics()).isEmpty();
        assertThat(r.note()).contains("归并后的条数没有减少").contains("保留归并前的清单");
    }

    @Test
    @DisplayName("模型把内容吞成了几句空话：大部分原有建议找不到对应，保留原清单")
    void swallowedContentKeepsOriginal() {
        FakeLlm llm = new FakeLlm();
        llm.answer = Map.of("topics", List.of(Map.of("topic", "全部", "suggestions",
                List.of("整体回归一遍核心链路", "把该测的都测到"))));

        SuggestionConsolidator.Result r = new SuggestionConsolidator(llm).consolidate(twelveSuggestions());

        assertThat(r.applied()).isFalse();
        assertThat(r.merged()).hasSize(12);
        assertThat(r.note()).contains("能在归并结果里找到对应").contains("保留归并前的清单");
    }

    @Test
    @DisplayName("模型调用失败 / 回的不是约定格式：保留原清单")
    void failuresKeepOriginal() {
        List<String> before = twelveSuggestions();

        FakeLlm throwing = new FakeLlm();
        throwing.failure = new IllegalStateException("timeout");
        SuggestionConsolidator.Result failed = new SuggestionConsolidator(throwing).consolidate(before);
        assertThat(failed.applied()).isFalse();
        assertThat(failed.merged()).isEqualTo(before);
        assertThat(failed.note()).isEqualTo("模型归并没有成功，保留归并前的清单");

        FakeLlm wrongShape = new FakeLlm();
        wrongShape.answer = Map.of("groups", List.of());
        SuggestionConsolidator.Result unparsable = new SuggestionConsolidator(wrongShape).consolidate(before);
        assertThat(unparsable.applied()).isFalse();
        assertThat(unparsable.merged()).isEqualTo(before);
        assertThat(unparsable.note()).contains("模型没有给出可用的归并结果");
    }

    @Test
    @DisplayName("建议超过 120 条时只把前面的送去归并，其余原样接在后面")
    void beyondMaxInputKeepsTheTail() {
        FakeLlm llm = new FakeLlm();
        List<String> before = new ArrayList<>(twelveSuggestions());
        for (int i = 0; i < 120; i++) {
            before.add("回归 /api/mod" + i + "/thing 的第 " + i + " 个场景");
        }
        // 模型把 108 个 mod 路径并成 4 条（每条列 27 个路径），6 对成对的建议并成 6 条
        List<String> mergedMod = new ArrayList<>();
        for (int g = 0; g < 4; g++) {
            List<String> paths = new ArrayList<>();
            for (int i = g * 27; i < (g + 1) * 27; i++) {
                paths.add("/api/mod" + i + "/thing");
            }
            mergedMod.add("回归这些接口的边界场景：" + String.join("、", paths));
        }
        List<String> all = twelveSuggestions();
        List<String> answer = new ArrayList<>(List.of(all.get(0), all.get(2), all.get(4), all.get(6), all.get(8), all.get(10)));
        answer.addAll(mergedMod);
        llm.answer = Map.of("topics", List.of(Map.of("topic", "全部", "suggestions", answer)));

        SuggestionConsolidator.Result r = new SuggestionConsolidator(llm).consolidate(before);

        // 前 120 条送去归并（12 条成对的 + 108 条 mod 路径的）→ 10 条；后面的 12 条原样保留 → 共 22 条
        assertThat(llm.lastPrompt.get()).startsWith("共 120 条建议：");
        assertThat(r.applied()).isTrue();
        assertThat(r.topics()).hasSize(1);
        assertThat(r.merged()).hasSize(22).endsWith(before.get(131));
        assertThat(r.note()).isEqualTo("已由模型按主题归并：132 条 → 22 条（1 个主题）");
    }

    @Test
    @DisplayName("解析：主题名缺了归到「其他」，空条目和重复条目丢掉，主题最多 8 个")
    void parseToleratesMessyAnswers() {
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            many.add(Map.of("topic", "主题" + i, "suggestions", List.of("建议" + i)));
        }

        List<TestScopeResult.SuggestionTopic> topics = SuggestionConsolidator.parse(Map.of("topics", new ArrayList<>(List.of(
                Map.of("suggestions", List.of(" 甲 ", "", "  ", "甲")),
                Map.of("topic", "", "suggestions", List.of("乙")),
                Map.of("topic", "有名字", "suggestions", List.of())
        ))));

        assertThat(topics).hasSize(2);
        assertThat(topics.get(0).getTopic()).isEqualTo("其他");
        assertThat(topics.get(0).getSuggestions()).containsExactly("甲");
        assertThat(topics.get(1).getTopic()).isEqualTo("其他");
        assertThat(topics.get(1).getSuggestions()).containsExactly("乙");

        List<Map<String, Object>> mixed = new ArrayList<>();
        mixed.add(Map.of("topic", "x", "suggestions", List.of("a")));
        mixed.add(Map.of("suggestions", 3));
        assertThat(SuggestionConsolidator.parse(Map.of("topics", mixed))).hasSize(1);
        assertThat(SuggestionConsolidator.parse(Map.of("topics", new ArrayList<>(many)))).hasSize(SuggestionConsolidator.MAX_TOPICS);
        assertThat(SuggestionConsolidator.parse(Map.of("result", List.of()))).isEmpty();
        assertThat(SuggestionConsolidator.parse(null)).isEmpty();
    }

    @Test
    @DisplayName("「找到对应」的判断：共用一个接口 / 类名，或者共用至少 3 个不常见的汉字词组")
    void coverageByAnchors() {
        // 没有标识符、汉字词组也对不上的，才算找不到对应
        assertThat(SuggestionConsolidator.coverage(
                List.of("回归 /api/orders 创建订单：金额为负数时应返回 400"),
                List.of("回归登录态刷新与续期"))).isZero();
        // 共用接口路径（哪怕其余措辞完全不同）
        assertThat(SuggestionConsolidator.coverage(
                List.of("回归 /api/xyz/doer 的一个场景"),
                List.of("另一个主题，但提到了 /api/xyz/doer"))).isEqualTo(1);

        // 没有标识符，靠汉字词组：同一件事的不同说法能对上，空话对不上
        assertThat(SuggestionConsolidator.coverage(
                List.of("已发货的订单不能取消，要补一条回归"),
                List.of("取消订单接口：已发货时取消应被拒绝"))).isEqualTo(1);
        assertThat(SuggestionConsolidator.coverage(
                List.of("已发货的订单不能取消，要补一条回归"),
                List.of("整体回归一遍核心链路"))).isZero();

        // 「回归」「接口」「建议」这种每条都有的词不算数
        assertThat(SuggestionConsolidator.coverage(
                List.of("回归建议：检查接口"),
                List.of("建议回归：接口检查"))).isZero();

        // 原清单是空的：没有可丢的内容
        assertThat(SuggestionConsolidator.coverage(List.of(), List.of("随便"))).isEqualTo(1);
    }
}
