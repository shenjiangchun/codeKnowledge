package com.huawei.hisi.mergeanalysis.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归建议去重（F09）：纯函数。文本规范化、相近判定、合并与上限都是确定性的，拿固定的输入断言固定的输出。
 */
@DisplayName("合入分析：回归建议跨批去重")
class RegressionSuggestionsTest {

    private static RegressionSuggestions.Suggestion s(String text, String... entries) {
        return RegressionSuggestions.Suggestion.of(text, Set.of(entries));
    }

    @Test
    @DisplayName("规范化：去掉序号、项目符号、空白、标点，全角转半角，字母转小写")
    void normalizeStripsMarkersWhitespaceAndPunctuation() {
        String base = RegressionSuggestions.normalize("回归认证与鉴权");
        assertThat(RegressionSuggestions.normalize("1. 回归认证与鉴权。")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("- 回归 认证与鉴权")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("（2）回归认证与鉴权")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("① 回归认证与鉴权！")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("1、回归认证与鉴权")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("第一条 回归认证与鉴权")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("• 回归认证与鉴权")).isEqualTo(base);
        assertThat(RegressionSuggestions.normalize("回归认证与鉴权")).isEqualTo("回归认证与鉴权");

        assertThat(RegressionSuggestions.normalize("回归 WebSocket、SSE 实时通信"))
                .isEqualTo(RegressionSuggestions.normalize("回归WebSocket／SSE实时通信"))
                .isEqualTo("回归websocketsse实时通信");
        assertThat(RegressionSuggestions.normalize("Verify JWT token")).isEqualTo("verifyjwttoken");
        assertThat(RegressionSuggestions.normalize(null)).isEmpty();
        assertThat(RegressionSuggestions.normalize("   ")).isEmpty();
        assertThat(RegressionSuggestions.normalize("1. ")).isEmpty();
    }

    @Test
    @DisplayName("相近度：相同或包含是 1，换说法的在阈值上下，各说各事的很低")
    void similarityIsDeterministic() {
        String a = RegressionSuggestions.normalize("验证数据库 schema 迁移脚本在升级链路中可重复执行");
        String b = RegressionSuggestions.normalize("检查数据库 schema 迁移脚本在升级链路中的可重复执行性");
        double near = RegressionSuggestions.similarity(a, b);
        assertThat(near).isGreaterThanOrEqualTo(RegressionSuggestions.NEAR_THRESHOLD).isLessThan(1.0);

        assertThat(RegressionSuggestions.similarity(a, a)).isEqualTo(1.0);
        assertThat(RegressionSuggestions.similarity("认证拦截规则", "确保所有接口走统一的认证拦截规则")).isEqualTo(1.0);
        assertThat(RegressionSuggestions.similarity(
                RegressionSuggestions.normalize("重点回归认证与鉴权：确保所有新增/变更接口均经过认证拦截"),
                RegressionSuggestions.normalize("回归数据库 schema 变更：表结构迁移正确"))).isLessThan(0.5);
        assertThat(RegressionSuggestions.similarity("abc", "abd")).isEqualTo(0.5);
        assertThat(RegressionSuggestions.similarity("", "")).isEqualTo(1.0);
        assertThat(RegressionSuggestions.similarity("", "x")).isZero();
    }

    @Test
    @DisplayName("完全相同的只留一条：同一批里、不同批之间都算")
    void exactDuplicatesCollapse() {
        List<RegressionSuggestions.Suggestion> raw = List.of(
                s("1. 回归认证与鉴权。"),
                s("第一批专用建议 alpha"),
                s("回归认证与鉴权"),
                s("第二批专用建议 bravo"),
                s("- 回归 认证与鉴权"));

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.kept()).containsExactly("回归认证与鉴权", "第一批专用建议 alpha", "第二批专用建议 bravo");
        assertThat(out.mergedAway()).isEqualTo(2);
        assertThat(out.droppedByEntryCap()).isZero();
        assertThat(out.droppedByTotalCap()).isZero();
    }

    @Test
    @DisplayName("相近的合并成一条，保留覆盖面最广（规范化后最长）的措辞，位置按首次出现")
    void nearDuplicatesKeepTheBroadestWording() {
        List<RegressionSuggestions.Suggestion> raw = List.of(
                s("验证数据库 schema 迁移脚本在升级链路中可重复执行"),
                s("第一批专用建议 alpha"),
                s("检查数据库 schema 迁移脚本在升级链路中的可重复执行性"));

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.kept()).hasSize(2);
        assertThat(out.kept().get(0)).isEqualTo("检查数据库 schema 迁移脚本在升级链路中的可重复执行性");
        assertThat(out.kept().get(1)).isEqualTo("第一批专用建议 alpha");
        assertThat(out.mergedAway()).isEqualTo(1);
    }

    @Test
    @DisplayName("话题相近但各说各事的建议不被合并（不做主题分类）")
    void sameTopicDifferentPointsAreKept() {
        List<RegressionSuggestions.Suggestion> raw = List.of(
                s("重点回归认证与鉴权：确保所有新增/变更接口均经过认证拦截，且权限校验不遗漏"),
                s("建议验证异步入口的鉴权与错误处理与全局认证拦截器的一致性，避免因重构导致公共拦截规则对该入口失效"),
                s("回归所有接口统一异常处理与认证拦截，确认重构后新增的拦截器不会对合法请求产生误拦截"));

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.kept()).hasSize(3);
        assertThat(out.mergedAway()).isZero();
    }

    @Test
    @DisplayName("同一个入口上最多留三条")
    void perEntryCap() {
        List<RegressionSuggestions.Suggestion> raw = List.of(
                s("alpha bravo charlie", "e1"),
                s("foxtrot golf hotel", "e1"),
                s("kilo lima mike", "e1"),
                s("november oscar papa", "e1"),
                s("quebec romeo sierra", "e2"));

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.kept()).containsExactly("alpha bravo charlie", "foxtrot golf hotel", "kilo lima mike",
                "quebec romeo sierra");
        assertThat(out.droppedByEntryCap()).isEqualTo(1);
        assertThat(out.droppedByTotalCap()).isZero();
    }

    @Test
    @DisplayName("总数的安全上限：超过才略去并计数；平时（几十条）碰不到")
    void totalCap() {
        List<RegressionSuggestions.Suggestion> raw = new ArrayList<>();
        int extra = 5;
        for (int i = 0; i < RegressionSuggestions.MAX_TOTAL + extra; i++) {
            // 「建议 + 两个不同的汉字 + 号」：任意两条最多共用到一半的二元组，不会被当成相近
            raw.add(s("建议" + (char) ('一' + i / 20) + (char) ('一' + i % 20) + "号"));
        }

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.kept()).hasSize(RegressionSuggestions.MAX_TOTAL);
        assertThat(out.droppedByTotalCap()).isEqualTo(extra);
        assertThat(out.mergedAway()).isZero();
        assertThat(out.kept().get(0)).isEqualTo(raw.get(0).text());
    }

    @Test
    @DisplayName("空的、只有标点的建议直接丢掉；空输入得到空输出")
    void blanksAreDropped() {
        assertThat(RegressionSuggestions.dedupe(List.of()).kept()).isEmpty();
        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(
                java.util.Arrays.asList(s(null), s("  "), s("1. "), s("-"), s("alpha bravo charlie")));
        assertThat(out.kept()).containsExactly("alpha bravo charlie");
        assertThat(out.mergedAway()).isZero();
    }

    @Test
    @DisplayName("合并后入口取并集：两条相近的建议分别提到 E1、E2，算一条、同时占两个入口的名额")
    void mergedClusterUnionsEntries() {
        // 第一条只提 E1、第二条只提 E2，两条相近合成一条；后面四条都只提 E2：
        // 并集算进去的话这条合并后的建议占掉了 E2 的一个名额，E2 上只能再放两条
        List<RegressionSuggestions.Suggestion> raw = List.of(
                s("验证数据库 schema 迁移脚本在升级链路中可重复执行", "e1"),
                s("检查数据库 schema 迁移脚本在升级链路中的可重复执行性", "e2"),
                s("foxtrot golf hotel", "e2"),
                s("kilo lima mike", "e2"),
                s("november oscar papa", "e2"),
                s("quebec romeo sierra", "e2"));

        RegressionSuggestions.Outcome out = RegressionSuggestions.dedupe(raw);

        assertThat(out.mergedAway()).isEqualTo(1);
        assertThat(out.kept()).hasSize(3);
        assertThat(out.kept().get(0)).isEqualTo("检查数据库 schema 迁移脚本在升级链路中的可重复执行性");
        assertThat(out.droppedByEntryCap()).isEqualTo(2);
        assertThat(out.droppedByTotalCap()).isZero();

        // 不合并的话（措辞差得很远）E2 上正好三条，一条都不用略去
        List<RegressionSuggestions.Suggestion> apart = List.of(
                s("验证数据库 schema 迁移脚本在升级链路中可重复执行", "e1"),
                s("foxtrot golf hotel", "e2"),
                s("kilo lima mike", "e2"),
                s("november oscar papa", "e2"));
        RegressionSuggestions.Outcome control = RegressionSuggestions.dedupe(apart);
        assertThat(control.kept()).hasSize(4);
        assertThat(control.droppedByEntryCap()).isZero();
    }
}
