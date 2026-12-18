package com.huawei.hisi.ram.nodes.impact;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.MethodBodyInfo;
import com.huawei.hisi.ram.nodes.impact.AffectedEntriesAnnotator.AnnotatedEntries;
import com.huawei.hisi.ram.nodes.impact.AffectedEntriesAnnotator.AnnotatedEntry;
import com.huawei.hisi.ram.nodes.impact.MethodTargetResolver.MethodTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 标注器对不上 nodeId 时的重试、驳回意见进提示词、给方法补说明。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AffectedEntriesAnnotator：nodeId 对不上重试一次")
class AffectedEntriesAnnotatorFeedbackTest {

    private static final String FEEDBACK = "1. deliver 不该算间接\n2. 间接影响的理由写得太笼统";

    private static final List<Entry> UPSTREAM = List.of(
            new Entry("n1", "ReqController", "deliver", "HTTP"),
            new Entry("n2", "ReqController", "list", "HTTP"));

    @Mock
    AgentLlmClient llm;
    @Mock
    KgMcpClient kg;

    private static Map<String, Object> analysis(String... pairs) {
        java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            item.put(pairs[i], pairs[i + 1]);
        }
        return Map.of("analysis", List.of(item));
    }

    @Test
    @DisplayName("第一次返回的 nodeId 全对不上：带合法清单重试一次，第二次对上就用第二次的结果")
    void wrongNodeIdsOnTheFirstTryAreRetriedWithTheValidList() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(analysis("nodeId", "entry-1", "relevance", "DIRECT", "reason", "直接相关"))
                .thenReturn(analysis("nodeId", "n1", "relevance", "DIRECT", "reason", "交付入口直接受影响",
                        "business_function", "协作交付接口"));

        AnnotatedEntries result = new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", UPSTREAM, "syncReqStatus", "/p");

        // n1 用的是重试那次的结果；n2 两次都没对上，如实标「未标注」
        assertThat(result.direct()).extracting(AnnotatedEntry::nodeId).containsExactly("n1");
        assertThat(result.direct().get(0).businessFunction()).isEqualTo("协作交付接口");
        assertThat(result.indirect()).extracting(AnnotatedEntry::nodeId).containsExactly("n2");
        assertThat(result.indirect().get(0).reason()).isEqualTo("未标注，默认间接");

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).completeJson(anyString(), prompts.capture(), anyInt());
        assertThat(prompts.getAllValues().get(0)).doesNotContain("原样复制");
        assertThat(prompts.getAllValues().get(1))
                .as("重试的提示词带着合法 nodeId 清单")
                .contains("原样复制").contains("- n1").contains("- n2");
    }

    @Test
    @DisplayName("重试一次仍对不上：回退「未标注，默认间接」，不再继续重试")
    void fallsBackToUnannotatedWhenTheRetryStillMisses() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(analysis("nodeId", "entry-1", "relevance", "DIRECT"))
                .thenReturn(analysis("nodeId", "entry-2", "relevance", "DIRECT"));

        AnnotatedEntries result = new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", UPSTREAM, "syncReqStatus", "/p");

        assertThat(result.direct()).isEmpty();
        assertThat(result.indirect()).extracting(AnnotatedEntry::reason)
                .containsExactly("未标注，默认间接", "未标注，默认间接");
        verify(llm, times(2)).completeJson(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("第一次只对上一部分：只把没对上的入口拿去重试")
    void onlyTheUnmatchedEntriesAreRetried() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(analysis("nodeId", "n1", "relevance", "DIRECT", "reason", "直接相关"))
                .thenReturn(analysis("nodeId", "n2", "relevance", "INDIRECT", "reason", "经调用链间接受影响"));

        AnnotatedEntries result = new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", UPSTREAM, "syncReqStatus", "/p");

        assertThat(result.direct()).extracting(AnnotatedEntry::nodeId).containsExactly("n1");
        assertThat(result.indirect()).extracting(AnnotatedEntry::nodeId).containsExactly("n2");
        assertThat(result.indirect().get(0).reason()).isEqualTo("经调用链间接受影响");

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).completeJson(anyString(), prompts.capture(), anyInt());
        assertThat(prompts.getAllValues().get(1)).contains("- n2").doesNotContain("- n1");
    }

    @Test
    @DisplayName("模型把 nodeId 写成「类名.方法名」且清单里唯一：算对上，不重试")
    void uniqueClassNameDotMethodIsAcceptedWithoutRetry() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(analysis("nodeId", "ReqController.deliver", "relevance", "DIRECT"));

        AnnotatedEntries result = new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", List.of(UPSTREAM.get(0)), "syncReqStatus", "/p");

        assertThat(result.direct()).extracting(AnnotatedEntry::nodeId).containsExactly("n1");
        verify(llm, times(1)).completeJson(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("驳回意见写进提示词；模型的逐条回应随结果带回")
    void feedbackGoesIntoThePromptAndResponsesComeBack() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt())).thenReturn(Map.of(
                "analysis", List.of(
                        Map.of("nodeId", "n1", "relevance", "DIRECT", "reason", "直接相关"),
                        Map.of("nodeId", "n2", "relevance", "INDIRECT", "reason", "间接受影响")),
                "feedback_responses", List.of("第 1 条已采纳：deliver 改为直接相关", "第 2 条：已重写理由")));

        AnnotatedEntries result = new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", UPSTREAM, "syncReqStatus", "/p", FEEDBACK);

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue())
                .contains("上一版结果被决策人驳回，意见如下，必须逐条回应：")
                .contains(FEEDBACK);
        assertThat(result.feedbackResponses())
                .containsExactly("第 1 条已采纳：deliver 改为直接相关", "第 2 条：已重写理由");
    }

    @Test
    @DisplayName("没被驳回时提示词里没有驳回段落")
    void noRejectionSectionWhenNotRejected() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(analysis("nodeId", "n1", "relevance", "DIRECT"));

        new AffectedEntriesAnnotator(llm, kg)
                .annotate("需求状态回卷", List.of(UPSTREAM.get(0)), "syncReqStatus", "/p");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue()).doesNotContain("驳回");
    }

    @Test
    @DisplayName("补说明：只把说明为空的方法交给模型，补出来的说明按 key 对回方法")
    void fillReasonsOnlyAsksForMethodsWithoutAReason() {
        when(llm.isAvailable()).thenReturn(true);
        when(kg.loadMethodBodies(anyList(), anyList())).thenReturn(List.of(
                new MethodBodyInfo("n1", "com.x.ReqService", "sync", null, "void sync() {}", "src/A.java")));
        when(llm.completeJson(anyString(), anyString(), anyInt())).thenReturn(Map.of(
                "reasons", List.of(Map.of("key", "n1", "reason", "同步状态时补上回卷判断"))));

        List<MethodTarget> targets = List.of(
                new MethodTarget("n1", "com.x.ReqService", "sync", ""),
                new MethodTarget("n2", "com.x.Other", "run", "已有说明"));

        Map<String, String> reasons = new AffectedEntriesAnnotator(llm, kg)
                .fillReasons("需求状态回卷", targets, "/p", null);

        assertThat(reasons).containsExactly(Map.entry("n1", "同步状态时补上回卷判断"));
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue())
                .contains("key=n1").doesNotContain("key=n2")
                .contains("void sync() {}");
        verify(kg).loadMethodBodies(List.of("n1"), List.of("/p"));
    }

    @Test
    @DisplayName("补说明：说明都有时不调模型")
    void fillReasonsSkipsTheModelWhenEveryReasonIsPresent() {
        List<MethodTarget> targets = List.of(
                new MethodTarget("n1", "com.x.ReqService", "sync", "已有说明"));

        Map<String, String> reasons = new AffectedEntriesAnnotator(llm, kg)
                .fillReasons("需求状态回卷", targets, "/p", null);

        assertThat(reasons).isEmpty();
        verify(llm, never()).completeJson(anyString(), anyString(), anyInt());
        verifyNoInteractions(kg);
    }

    @Test
    @DisplayName("补说明：模型返回的 key 对不上时不采纳，带合法清单重试一次")
    void fillReasonsDropsUnknownKeysAndRetriesOnce() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(Map.of("reasons", List.of(Map.of("key", "n9", "reason", "不相干的说明"))))
                .thenReturn(Map.of("reasons", List.of(Map.of("key", "n1", "reason", "重试后补出的说明"))));

        List<MethodTarget> targets = List.of(new MethodTarget("n1", "com.x.ReqService", "sync", null));

        Map<String, String> reasons = new AffectedEntriesAnnotator(llm, kg)
                .fillReasons("需求状态回卷", targets, "/p", FEEDBACK);

        assertThat(reasons).containsExactly(Map.entry("n1", "重试后补出的说明"));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).completeJson(anyString(), prompts.capture(), anyInt());
        assertThat(prompts.getAllValues().get(1)).contains("- n1");
        assertThat(prompts.getAllValues().get(0)).contains(FEEDBACK);
    }
}
