package com.huawei.hisi.ram.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentbase.AgentRegistry;
import com.huawei.hisi.piagent.FlowToolManifest;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 多轮对话的上下文（2026-12-14 真机实测：历史只带了上一条回答的第一行，之前的提问都没带）。
 * 事件用真实的落库格式：提问是 {@code USER_MSG{text}}，回答是同一 turnId 的 {@code CHECKPOINT{finalText}}。
 */
@DisplayName("ChatContextBuilder 历史轮次与工具清单")
class ChatContextBuilderHistoryTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AgentEventRepository eventRepository = mock(AgentEventRepository.class);
    private final ChatContextBuilder builder = new ChatContextBuilder(eventRepository, objectMapper);

    private AgentEvent userMsg(String turnId, String text) {
        return event(EventType.USER_MSG, Map.of("turnId", turnId, "text", text));
    }

    private AgentEvent answer(String turnId, String finalText) {
        return event(EventType.CHECKPOINT, Map.of("turnId", turnId, "summary", "首行", "finalText", finalText));
    }

    private AgentEvent event(EventType type, Map<String, Object> payload) {
        try {
            return AgentEvent.builder().sessionId(9L).type(type)
                    .payload(objectMapper.writeValueAsString(payload)).build();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("四轮历史：带上最近 3 轮的提问和回答，更早的一轮不带；本轮刚记下的提问不重复")
    void carriesTheLastThreeTurns() {
        List<AgentEvent> events = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            events.add(userMsg("t" + i, "QUESTION-" + i));
            events.add(answer("t" + i, "ANSWER-" + i));
        }
        // 编排器在拼上下文之前已经把本轮的提问记成了事件，这一条不算历史
        events.add(userMsg("t5", "QUESTION-5"));
        when(eventRepository.findBySessionId(9L)).thenReturn(events);

        ChatContextBuilder.ChatContext ctx = builder.buildContext(9L, "QUESTION-5", List.of("/proj/a"));

        assertThat(ctx.userPrompt())
                .contains("[历史会话上下文")
                .contains("问：QUESTION-2").contains("答：ANSWER-2")
                .contains("问：QUESTION-3").contains("答：ANSWER-3")
                .contains("问：QUESTION-4").contains("答：ANSWER-4")
                .doesNotContain("QUESTION-1").doesNotContain("ANSWER-1")
                .contains("[当前问题 / Current Question]\nQUESTION-5");
        assertThat(ctx.userPrompt().split("QUESTION-5", -1)).as("本轮的问题只在当前问题里出现一次").hasSize(2);
        // 先发生的在前，最近一轮标明
        assertThat(ctx.userPrompt().indexOf("ANSWER-2")).isLessThan(ctx.userPrompt().indexOf("ANSWER-3"));
        assertThat(ctx.userPrompt().indexOf("ANSWER-3")).isLessThan(ctx.userPrompt().indexOf("ANSWER-4"));
        assertThat(ctx.userPrompt()).contains("--- 第 3 轮（最近一轮） ---");
    }

    @Test
    @DisplayName("较早的回答截断到约 3000 字，最近一轮尽量完整")
    void olderAnswersAreTruncatedButTheLatestIsWhole() {
        String longOlder = "旧".repeat(5000);
        String longLatest = "新".repeat(5000);
        when(eventRepository.findBySessionId(9L)).thenReturn(List.of(
                userMsg("t1", "Q1"), answer("t1", longOlder),
                userMsg("t2", "Q2"), answer("t2", longLatest),
                userMsg("t3", "Q3")));

        String prompt = builder.buildContext(9L, "Q3", List.of("/proj/a")).userPrompt();

        assertThat(prompt).contains("旧".repeat(3000) + "\n…（已截断，原文共 5000 字）");
        assertThat(prompt).doesNotContain("旧".repeat(3001));
        assertThat(prompt).contains(longLatest);
    }

    @Test
    @DisplayName("被打断的一轮用留下的部分回答；出错没留下回答的一轮不进历史")
    void interruptedTurnKeepsItsPartialTextAndFailedTurnsAreDropped() {
        when(eventRepository.findBySessionId(9L)).thenReturn(List.of(
                userMsg("t1", "Q1"),
                event(EventType.TURN_INTERRUPTED, Map.of("turnId", "t1", "partialText", "PART-ANSWER-1", "reason", "user_interrupt")),
                userMsg("t2", "FAILED-QUESTION"),
                event(EventType.ERROR, Map.of("turnId", "t2", "error", "boom")),
                userMsg("t3", "Q3")));

        String prompt = builder.buildContext(9L, "Q3", List.of("/proj/a")).userPrompt();

        assertThat(prompt)
                .contains("问：Q1").contains("答：PART-ANSWER-1").contains("被用户打断")
                .doesNotContain("FAILED-QUESTION");
    }

    @Test
    @DisplayName("没有历史时不带历史段落")
    void noHistoryNoSection() {
        when(eventRepository.findBySessionId(9L)).thenReturn(List.of(userMsg("t1", "第一个问题")));

        String prompt = builder.buildContext(9L, "第一个问题", List.of("/proj/a")).userPrompt();

        assertThat(prompt).doesNotContain("历史会话上下文").isEqualTo("[当前问题 / Current Question]\n第一个问题");
    }

    @Test
    @DisplayName("系统提示里的工具清单与实际绑定的工具一致；不再写不存在的工具和轮数上限")
    void toolListMatchesTheBoundTools() {
        Set<String> bound = FlowToolManifest.forFlow(AgentRegistry.agent("ram-chat").orElseThrow().flow()).tools();

        assertThat(ChatContextBuilder.boundTools()).isEqualTo(bound);
        String prompt = builder.buildSystemPrompt(List.of("/proj/a"));
        for (String tool : bound) {
            assertThat(prompt).contains(tool);
        }
        assertThat(prompt)
                .contains("mcp__hisi_mcp_inproc__hybrid_search：语义 + 关键词混合检索方法节点")
                .contains("- read：读取文件内容")
                .doesNotContain("generate_project_overview")
                .doesNotContain("grep_project")
                .doesNotContain("工具调用上限 10 轮")
                .contains("约 900 秒");
    }

    @Test
    @DisplayName("多仓提示词：列出的每个作用域都带仓库/物理路径说明")
    void multipleScopesIncludeCatalogHints() {
        String prompt = builder.buildSystemPrompt(List.of("repo_a", "repo_b"));
        assertThat(prompt)
                .contains("[项目路径 / Project Path]")
                .contains("- repo_a")
                .contains("- repo_b")
                .contains("本会话绑定多个仓库");
    }

    @Test
    @DisplayName("没有绑定工具时如实说明")
    void noToolsSaysSo() {
        String prompt = builder.buildSystemPrompt(List.of(), Set.of());

        assertThat(prompt).contains("本会话没有绑定工具").doesNotContain("mcp__");
    }
}
