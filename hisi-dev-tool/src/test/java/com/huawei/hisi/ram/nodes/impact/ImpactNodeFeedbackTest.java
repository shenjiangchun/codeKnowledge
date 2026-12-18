package com.huawei.hisi.ram.nodes.impact;

import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.nodes.RejectionFeedback;
import com.huawei.hisi.ram.nodes.impact.AffectedEntriesAnnotator.AnnotatedEntries;
import com.huawei.hisi.ram.nodes.impact.AffectedEntriesAnnotator.AnnotatedEntry;
import com.huawei.hisi.ram.nodes.impact.MethodTargetResolver.MethodTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 影响分析节点：驳回意见交给标注器，模型的逐条回应进输出；说明为空的目标方法让模型补。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ImpactNode：驳回意见与方法说明")
class ImpactNodeFeedbackTest {

    private static final String FEEDBACK = "1. deliver 不该算间接";

    @Mock
    KgMcpClient kg;
    @Mock
    MethodTargetResolver methodTargetResolver;
    @Mock
    InvolvedRingResolver involvedRingResolver;
    @Mock
    ScopeNarrowingService scopeNarrowingService;
    @Mock
    AffectedEntriesAnnotator affectedEntriesAnnotator;
    @Mock
    RiskScorer riskScorer;
    @Mock
    DeterministicValidator deterministicValidator;

    private ImpactNode node() {
        return new ImpactNode(kg, methodTargetResolver, involvedRingResolver,
                scopeNarrowingService, affectedEntriesAnnotator, riskScorer, deterministicValidator);
    }

    private void stubHappyPath(List<MethodTarget> targets, List<Entry> upstream) {
        when(methodTargetResolver.resolve(any(), any(), anyString())).thenReturn(targets);
        when(kg.rootEntryAncestors(any(), anyList(), anyInt())).thenReturn(upstream);
        when(riskScorer.score(any(), any(), any())).thenReturn(new RiskScore(3.5, RiskLevel.LOW));
        when(deterministicValidator.validate(any(), any(), any(), anyString()))
                .thenReturn(new DeterministicValidator.ValidationOutcome(true, List.of()));
    }

    @Test
    @DisplayName("节点输入里有驳回意见：交给标注器，回应进输出与报告")
    void rejectionFeedbackReachesTheAnnotatorAndResponsesReachTheOutput() {
        stubHappyPath(
                List.of(new MethodTarget("t1", "RequireStatusServiceImpl", "syncReqStatus", "目标方法")),
                List.of(new Entry("e1", "ReqController", "deliver", "HTTP")));
        AnnotatedEntries annotated = new AnnotatedEntries(
                List.of(AnnotatedEntry.shallow("e1", "ReqController", "deliver", "HTTP", "DIRECT", "直接相关")),
                List.of(),
                List.of("第 1 条已采纳：deliver 改为直接相关"));
        when(affectedEntriesAnnotator.annotate(anyString(), any(), anyString(), anyString(), eq(FEEDBACK)))
                .thenReturn(annotated);

        Map<String, Object> out = node().execute(Map.of(
                "intent", "需求状态回卷",
                "projectHints", List.of("/p"),
                "target_methods", List.of("RequireStatusServiceImpl#syncReqStatus"),
                RejectionFeedback.KEY, FEEDBACK));

        verify(affectedEntriesAnnotator, never()).annotate(anyString(), any(), anyString(), anyString());
        assertThat(out.get(RejectionFeedback.RESPONSES_KEY))
                .isEqualTo(List.of("第 1 条已采纳：deliver 改为直接相关"));
        assertThat((String) out.get("markdown_report"))
                .contains("### 对驳回意见的回应")
                .contains("第 1 条已采纳：deliver 改为直接相关");
    }

    @Test
    @DisplayName("没有被驳回时仍走四参标注，输出里没有回应键")
    void noFeedbackKeepsThePlainAnnotation() {
        stubHappyPath(
                List.of(new MethodTarget("t1", "RequireStatusServiceImpl", "syncReqStatus", "目标方法")),
                List.of(new Entry("e1", "ReqController", "deliver", "HTTP")));
        when(affectedEntriesAnnotator.annotate(anyString(), any(), anyString(), anyString()))
                .thenReturn(new AnnotatedEntries(
                        List.of(AnnotatedEntry.shallow("e1", "ReqController", "deliver", "HTTP", "DIRECT", "直接相关")),
                        List.of()));

        Map<String, Object> out = node().execute(Map.of(
                "intent", "需求状态回卷",
                "projectHints", List.of("/p"),
                "target_methods", List.of("RequireStatusServiceImpl#syncReqStatus")));

        verify(affectedEntriesAnnotator, never()).annotate(any(), any(), any(), any(), any());
        assertThat(out).doesNotContainKey(RejectionFeedback.RESPONSES_KEY);
        assertThat((String) out.get("markdown_report")).doesNotContain("对驳回意见的回应");
    }

    @Test
    @DisplayName("目标方法的说明为空：让模型补，补出来的写进影响分析表")
    void blankReasonsAreFilledByTheAnnotator() {
        stubHappyPath(List.of(new MethodTarget("n1", "OrderService", "createOrder", "")), List.of());
        when(affectedEntriesAnnotator.fillReasons(anyString(), anyList(), anyString(), isNull()))
                .thenReturn(Map.of("n1", "创建订单时补上支付重试"));
        when(affectedEntriesAnnotator.annotate(anyString(), any(), anyString(), anyString()))
                .thenReturn(new AnnotatedEntries(List.of(), List.of()));

        Map<String, Object> out = node().execute(Map.of(
                "intent", "add payment retry",
                "projectHints", List.of("/p"),
                "target_methods", List.of("OrderService#createOrder")));

        @SuppressWarnings("unchecked")
        List<Map<String, String>> methods = (List<Map<String, String>>) out.get("methods_to_modify");
        assertThat(methods).hasSize(1);
        assertThat(methods.get(0).get("reason")).isEqualTo("创建订单时补上支付重试");
        assertThat((String) out.get("markdown_report")).contains("创建订单时补上支付重试");
    }

    @Test
    @DisplayName("模型没补出说明：保持空白，不影响流程")
    void blankReasonsStayBlankWhenNothingIsFilled() {
        stubHappyPath(List.of(new MethodTarget("n1", "OrderService", "createOrder", "")), List.of());
        when(affectedEntriesAnnotator.fillReasons(anyString(), anyList(), anyString(), isNull()))
                .thenReturn(Map.of());
        when(affectedEntriesAnnotator.annotate(anyString(), any(), anyString(), anyString()))
                .thenReturn(new AnnotatedEntries(List.of(), List.of()));

        Map<String, Object> out = node().execute(Map.of(
                "intent", "add payment retry",
                "projectHints", List.of("/p"),
                "target_methods", List.of("OrderService#createOrder")));

        @SuppressWarnings("unchecked")
        List<Map<String, String>> methods = (List<Map<String, String>>) out.get("methods_to_modify");
        assertThat(methods.get(0).get("reason")).isEmpty();
        assertThat((String) out.get("reasoning")).contains("保持空白");
    }

    @Test
    @DisplayName("说明都已有时不去调模型")
    void reasonsAlreadyPresentSkipTheModel() {
        stubHappyPath(List.of(new MethodTarget("n1", "OrderService", "createOrder", "已有说明")), List.of());
        when(affectedEntriesAnnotator.annotate(anyString(), any(), anyString(), anyString()))
                .thenReturn(new AnnotatedEntries(List.of(), List.of()));

        node().execute(Map.of(
                "intent", "add payment retry",
                "projectHints", List.of("/p"),
                "target_methods", List.of("OrderService#createOrder")));

        verify(affectedEntriesAnnotator, never()).fillReasons(any(), any(), any(), any());
    }
}
