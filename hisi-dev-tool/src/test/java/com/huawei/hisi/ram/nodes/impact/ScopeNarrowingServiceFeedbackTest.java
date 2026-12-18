package com.huawei.hisi.ram.nodes.impact;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.MethodBodyInfo;
import com.huawei.hisi.ram.kg.dto.Seed;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 候选筛选读人工门的驳回意见：意见写进提示词，让筛选按意见重新判断关联性。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeNarrowingService：提示词带驳回意见")
class ScopeNarrowingServiceFeedbackTest {

    private static final List<Seed> CANDIDATES = List.of(new Seed("s1", 0.9, "SkillService#list"));

    @Mock
    AgentLlmClient llm;
    @Mock
    KgMcpClient kg;

    @Test
    @DisplayName("带驳回意见的重跑：意见原文进提示词")
    void feedbackGoesIntoThePrompt() {
        when(llm.isAvailable()).thenReturn(true);
        when(kg.loadMethodBodies(anyList(), anyList())).thenReturn(List.of(
                new MethodBodyInfo("s1", "com.x.SkillService", "list", null, "void list() {}", "src/A.java")));
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(Map.of("analysis", List.of(Map.of("nodeId", "s1", "relevance", "DIRECT"))));

        List<Seed> kept = new ScopeNarrowingService(llm, kg)
                .narrow("加 riskLevel 过滤", CANDIDATES, "/p", "1. 漏了空列表的场景\n2. 不该带 SkillController");

        assertThat(kept).extracting(Seed::nodeId).containsExactly("s1");
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue())
                .contains("上一版结果被决策人驳回，意见如下，必须逐条回应：")
                .contains("1. 漏了空列表的场景\n2. 不该带 SkillController");
    }

    @Test
    @DisplayName("没有被驳回时提示词里没有驳回段落")
    void noRejectionSectionWhenNotRejected() {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt()))
                .thenReturn(Map.of("analysis", List.of(Map.of("nodeId", "s1", "relevance", "DIRECT"))));

        new ScopeNarrowingService(llm, kg).narrow("加 riskLevel 过滤", CANDIDATES, "/p");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(anyString(), prompt.capture(), anyInt());
        assertThat(prompt.getValue()).doesNotContain("驳回");
    }
}
