package com.huawei.hisi.ram.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentbase.ReActSession;
import com.huawei.hisi.ram.chat.dto.TurnResult;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 输出增量合并落库（2026-12-14 真机实测：一轮回答每个增量写一条记录，一次下来几千条）。
 * WebSocket 仍然逐条推；落库攒够 300 字或隔 1 秒才写一条，一轮结束前把剩下的写掉；拼起来仍是全文。
 * 运行时换成假的：按顺序吐增量；时钟换成可控的。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RamChatOrchestrator 输出增量合并落库")
class RamChatDeltaBatchTest {

    private static final String CHARS = "一二三四五六七八九十";

    @Mock private AgentEventRepository eventRepository;
    @Mock private ReActSession reactSession;
    @Mock private ChatContextBuilder contextBuilder;
    @Mock private RamChatWebSocketHandler wsHandler;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TurnRegistry turnRegistry = new TurnRegistry();
    private final AtomicLong clock = new AtomicLong();
    private final AtomicLong seq = new AtomicLong();
    private final List<AgentEvent> appended = new ArrayList<>();
    private RamChatOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        RamChatOrchestrator real = new RamChatOrchestrator(
                eventRepository, reactSession, contextBuilder, wsHandler, objectMapper, turnRegistry);
        ReflectionTestUtils.setField(real, "asyncExecutor", directExecutor());
        real.nanoClock = clock::get;
        orchestrator = real;
        // 只走打断路径的用例不会拼上下文，所以这里的桩允许用不上
        lenient().when(contextBuilder.buildContext(anyLong(), anyString(), anyList()))
                .thenReturn(new ChatContextBuilder.ChatContext("sys", "user"));
        lenient().when(eventRepository.append(any(AgentEvent.class))).thenAnswer(inv -> {
            AgentEvent ev = inv.getArgument(0);
            appended.add(ev);
            long id = seq.incrementAndGet();
            return AgentEvent.builder().id(id).sessionId(ev.getSessionId()).seq(id)
                    .type(ev.getType()).payload(ev.getPayload()).build();
        });
    }

    /** 让假的运行时吐出 count 个增量，每个一个字；相邻两个增量之间时钟走 stepNanos。 */
    private void streamDeltas(int count, long stepNanos) {
        when(reactSession.run(any(), anyString(), any(), anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Consumer<Map<String, Object>> sink = inv.getArgument(5);
                    for (int i = 0; i < count; i++) {
                        clock.addAndGet(stepNanos);
                        sink.accept(Map.of("type", "message_update",
                                "assistantMessageEvent", Map.of("type", "text_delta", "delta", charAt(i))));
                    }
                    return ReActSession.Result.of("最终回答", null, null);
                });
    }

    private static String charAt(int i) {
        return String.valueOf(CHARS.charAt(i % CHARS.length()));
    }

    private static String textOf(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(charAt(i));
        }
        return sb.toString();
    }

    /** 落库的增量事件里的 delta，按落库顺序。 */
    private List<String> persistedDeltas() {
        List<String> out = new ArrayList<>();
        for (AgentEvent ev : appended) {
            if (ev.getType() == EventType.ASSISTANT_DELTA) {
                out.add(String.valueOf(parse(ev.getPayload()).get("delta")));
            }
        }
        return out;
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<EventType> appendedTypes() {
        return appended.stream().map(AgentEvent::getType).toList();
    }

    @Test
    @DisplayName("2000 个增量：落库条数远小于 2000，拼起来等于全文；WebSocket 仍然逐条推")
    void twoThousandDeltasCollapseIntoAFewRows() {
        streamDeltas(2000, 0L);

        TurnResult result = orchestrator.runTurn(7L, "问一下项目结构", List.of("/proj/a"));

        assertThat(result.status()).isEqualTo("DONE");
        List<String> deltas = persistedDeltas();
        assertThat(deltas).as("按 300 字一条合并落库").hasSizeLessThanOrEqualTo(50).isNotEmpty();
        assertThat(String.join("", deltas)).isEqualTo(textOf(2000));
        assertThat(deltas).allSatisfy(d -> assertThat(d.length()).isLessThanOrEqualTo(300));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ws = ArgumentCaptor.forClass(Map.class);
        verify(wsHandler, times(2002)).pushEvent(eq(7L), ws.capture());
        assertThat(ws.getAllValues().stream().filter(e -> "assistant_delta".equals(e.get("type")))).hasSize(2000);
        assertThat(ws.getAllValues().stream().filter(e -> "assistant_delta".equals(e.get("type")))
                .map(e -> String.valueOf(e.get("delta"))).reduce("", String::concat))
                .isEqualTo(textOf(2000));
    }

    @Test
    @DisplayName("输出很慢时按时间落库：攒够 1 秒写一条")
    void slowStreamFlushesOnceASecond() {
        streamDeltas(6, TimeUnit.MILLISECONDS.toNanos(600));

        orchestrator.runTurn(7L, "问一下项目结构", List.of("/proj/a"));

        assertThat(persistedDeltas()).containsExactly("一二三", "四五六");
    }

    @Test
    @DisplayName("收尾时把攒下的增量写掉，排在检查点前面")
    void remainderIsFlushedBeforeTheCheckpoint() {
        streamDeltas(5, 0L);

        orchestrator.runTurn(7L, "问一下项目结构", List.of("/proj/a"));

        assertThat(appendedTypes()).containsExactly(
                EventType.USER_MSG, EventType.ASSISTANT_DELTA, EventType.CHECKPOINT);
        assertThat(persistedDeltas()).containsExactly("一二三四五");
    }

    @Test
    @DisplayName("被打断：攒下的增量先落库再写 TURN_INTERRUPTED，之后的增量不再收")
    void interruptFlushesBeforeSealing() {
        TurnRegistry.ActiveTurn turn = new TurnRegistry.ActiveTurn(
                "t-int", 7L, () -> { }, new StringBuilder(), Instant.now(), null);
        turnRegistry.register(7L, turn);
        RamChatOrchestrator.DeltaBatcher batcher = orchestrator.new DeltaBatcher(7L, "t-int", turn.partialBuf());
        @SuppressWarnings("unchecked")
        Map<Long, RamChatOrchestrator.DeltaBatcher> batchers =
                (Map<Long, RamChatOrchestrator.DeltaBatcher>) ReflectionTestUtils.getField(orchestrator, "batchers");
        batchers.put(7L, batcher);
        assertThat(batcher.add("一二")).isTrue();
        assertThat(batcher.add("三四")).isTrue();
        RamChatOrchestrator spied = spy(orchestrator);
        doReturn(new TurnResult("stub-turn", "DONE", "", List.of(), null))
                .when(spied).runTurn(anyLong(), anyString(), anyList());

        spied.injectAndContinue(7L, "下一问", List.of("/proj"));

        assertThat(appendedTypes()).containsExactly(EventType.ASSISTANT_DELTA, EventType.TURN_INTERRUPTED);
        assertThat(persistedDeltas()).containsExactly("一二三四");
        assertThat(parse(appended.get(1).getPayload()).get("partialText")).isEqualTo("一二三四");
        assertThat(batcher.add("五六")).as("已经封住：正在被打断的一轮不再收增量").isFalse();
        batcher.flush();
        assertThat(persistedDeltas()).containsExactly("一二三四");
    }

    @Test
    @DisplayName("没有进行中的轮次时，打断前的落库什么都不做")
    void interruptWithoutActiveTurnIsANoOp() {
        RamChatOrchestrator spied = spy(orchestrator);
        doReturn(new TurnResult("stub-turn", "DONE", "", List.of(), null))
                .when(spied).runTurn(anyLong(), anyString(), anyList());

        spied.injectAndContinue(7L, "下一问", List.of("/proj"));

        assertThat(appended).isEmpty();
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown = false;

            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }
}
