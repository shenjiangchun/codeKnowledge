package com.huawei.hisi.ram.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentbase.AgentRegistry;
import com.huawei.hisi.agentbase.ReActSession;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v6.0 T2.3：MCP 不再有任何写工具，RAM 对话助手纯只读——控制器传进来的用户 JWT 不交给 pi 会话。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RamChatOrchestrator：对话助手不再带用户令牌")
class RamChatOrchestratorScopeTokenTest {

    @Mock private AgentEventRepository eventRepository;
    @Mock private ReActSession reactSession;
    @Mock private ChatContextBuilder contextBuilder;
    @Mock private RamChatWebSocketHandler wsHandler;
    @Mock private TurnRegistry turnRegistry;

    private RamChatOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        orchestrator = new RamChatOrchestrator(eventRepository, reactSession, contextBuilder, wsHandler,
                new ObjectMapper(), turnRegistry);
        // 提交的任务在调用线程上执行，断言不需要等待
        ReflectionTestUtils.setField(orchestrator, "asyncExecutor", new AbstractExecutorService() {
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        });
    }

    private void stubOneTurn() {
        when(eventRepository.append(any(AgentEvent.class))).thenAnswer(inv -> {
            AgentEvent ev = inv.getArgument(0);
            return AgentEvent.builder().id(1L).sessionId(ev.getSessionId()).seq(1L).type(ev.getType())
                    .payload(ev.getPayload()).idempotencyKey(ev.getIdempotencyKey()).createdAt(1L).build();
        });
        when(contextBuilder.buildContext(eq(7L), anyString(), anyList()))
                .thenReturn(new ChatContextBuilder.ChatContext("系统", "用户"));
        when(reactSession.run(any(), anyString(), any(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new ReActSession.Result("好的", null, null));
    }

    @Test
    @DisplayName("三个入口都一样：传了用户 JWT 也不会交给 agent 会话")
    void theUserTokenIsNeverHandedToTheAgentSession() {
        stubOneTurn();

        orchestrator.runTurn(7L, "帮我发起分析", List.of("/p"), "user-jwt");
        orchestrator.startTurnAsync(7L, "帮我发起分析", List.of("/p"), "user-jwt");
        orchestrator.injectAndContinue(7L, "帮我发起分析", List.of("/p"), "user-jwt");

        verify(reactSession, times(3)).run(
                eq(AgentRegistry.agent("ram-chat").orElseThrow()), startsWith("ram-chat-"), any(), eq("系统"), eq("用户"),
                any(), any(), isNull());
    }
}
