package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.workflow.ClarifyRequiredException;
import com.huawei.hisi.workflow.DagExecutor;
import com.huawei.hisi.workflow.DagNode;
import com.huawei.hisi.workflow.ExecutionResult;
import com.huawei.hisi.workflow.NodeEventSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「当前节点」随阶段更新（P34）：每个节点真正开始执行时，会话行里的 currentNode 换成那个节点。
 * 以前建会话时写死 diff_extract 之后再也不改，页面上一路显示第一步。
 */
@DisplayName("合入分析：当前节点随阶段更新")
class MergeAnalysisServiceCurrentNodeTest {

    private AgentSessionRepository sessionRepository;
    private AgentEventRepository eventRepository;
    private DagExecutor dagExecutor;
    private MergeAnalysisService service;

    /** 记下自己被执行了几次的节点；可以指定抛错。 */
    static class RecordingNode implements DagNode {
        final String name;
        final List<String> log;
        final RuntimeException failure;

        RecordingNode(String name, List<String> log) {
            this(name, log, null);
        }

        RecordingNode(String name, List<String> log, RuntimeException failure) {
            this.name = name;
            this.log = log;
            this.failure = failure;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String agentId() {
            return name + "-v1";
        }

        @Override
        public Map<String, Object> execute(Map<String, Object> input) throws ClarifyRequiredException {
            log.add(name);
            if (failure != null) {
                throw failure;
            }
            return new LinkedHashMap<>(input);
        }
    }

    @BeforeEach
    void setUp() {
        sessionRepository = mock(AgentSessionRepository.class);
        eventRepository = mock(AgentEventRepository.class);
        dagExecutor = mock(DagExecutor.class);
        MergeAnalysisDagNodes dagNodes = mock(MergeAnalysisDagNodes.class);
        when(dagNodes.nodes()).thenReturn(List.of(
                new RecordingNode("diff_extract", new ArrayList<>()),
                new RecordingNode("impact_analysis", new ArrayList<>()),
                new RecordingNode("test_scope", new ArrayList<>())));
        service = new MergeAnalysisService(sessionRepository, eventRepository, dagExecutor, dagNodes, new ObjectMapper());
    }

    /** 让 DagExecutor 真的逐个执行传进去的节点（就像生产里那样），返回执行完的输出。 */
    private void executorRunsNodesInOrder() {
        when(dagExecutor.run(any(), eq(42L), any(), any())).thenAnswer(inv -> {
            List<DagNode> nodes = inv.getArgument(0);
            Map<String, Object> input = inv.getArgument(2);
            for (DagNode node : nodes) {
                input = node.execute(input);
            }
            return new ExecutionResult(42L, SessionStatus.DONE, List.of(), List.of(), input);
        });
    }

    /** 会话行里现在的「当前节点」。 */
    private String rowCurrentNode;

    /** 假装是一张会话表：读出来的是上一次写进去的那一行（update 不回头改传入的实例，和真仓储一样）。 */
    private void sessionRowStartsAt(String currentNode) {
        rowCurrentNode = currentNode;
        when(sessionRepository.findById(42L)).thenAnswer(inv -> {
            // 像真会话行一样带上分支：重跑时要从会话行里取回上下文
            AgentSession s = AgentSession.builder().userId("merge-analysis").status(SessionStatus.RUNNING)
                    .projectPaths("/p").sourceBranch("feature").targetBranch("master").build();
            s.setId(42L);
            s.setCurrentNode(rowCurrentNode);
            return Optional.of(s);
        });
        org.mockito.Mockito.doAnswer(inv -> {
            AgentSession saved = inv.getArgument(0);
            rowCurrentNode = saved.getCurrentNode();
            return Optional.of(saved);
        }).when(sessionRepository).update(any());
    }

    private MergeAnalysisService serviceWith(DagNode... nodes) {
        MergeAnalysisDagNodes dagNodes = mock(MergeAnalysisDagNodes.class);
        when(dagNodes.nodes()).thenReturn(List.of(nodes));
        return new MergeAnalysisService(sessionRepository, eventRepository, dagExecutor, dagNodes, new ObjectMapper());
    }

    @Test
    @DisplayName("执行到哪个节点，会话的 currentNode 就改成哪个节点（顺序 = 节点顺序）")
    void currentNodeFollowsTheExecutingNode() {
        List<String> executed = new ArrayList<>();
        service = serviceWith(new RecordingNode("diff_extract", executed), new RecordingNode("impact_analysis", executed),
                new RecordingNode("test_scope", executed));
        // 上一次停在最后一步；这次从头跑，应该一步步改过去
        sessionRowStartsAt("test_scope");
        executorRunsNodesInOrder();

        service.executeAnalysis(42L, "/p", "src", "dst", null);

        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository, org.mockito.Mockito.times(3)).update(saved.capture());
        assertThat(saved.getAllValues()).extracting(AgentSession::getCurrentNode)
                .containsExactly("diff_extract", "impact_analysis", "test_scope");
        assertThat(rowCurrentNode).isEqualTo("test_scope");
        assertThat(executed).containsExactly("diff_extract", "impact_analysis", "test_scope");
        // 分析照常跑完，停在确认门
        verify(sessionRepository).updateStatus(42L, SessionStatus.WAITING_CONFIRM);
    }

    @Test
    @DisplayName("节点名没变就不写（第一个节点本来就是 diff_extract）")
    void unchangedNodeIsNotRewritten() {
        List<String> log = new ArrayList<>();
        service = serviceWith(new RecordingNode("diff_extract", log));
        sessionRowStartsAt("diff_extract");
        executorRunsNodesInOrder();

        service.executeAnalysis(42L, "/p", "src", "dst", null);

        verify(sessionRepository, never()).update(any());
        assertThat(log).containsExactly("diff_extract");
    }

    @Test
    @DisplayName("写会话失败不影响分析；会话不在了也不报错")
    void repositoryFailuresDoNotBreakTheAnalysis() {
        when(sessionRepository.findById(42L)).thenThrow(new IllegalStateException("db locked"));

        MergeAnalysisService.markCurrentNode(42L, "impact_analysis", sessionRepository);
        MergeAnalysisService.markCurrentNode(42L, "impact_analysis", null);
        when(sessionRepository.findById(43L)).thenReturn(Optional.empty());
        MergeAnalysisService.markCurrentNode(43L, "impact_analysis", sessionRepository);

        verify(sessionRepository, never()).update(any());
    }

    @Test
    @DisplayName("包装是透明的：节点名、agentId、输入、过程消息通道原样交给真正的节点")
    void wrapperDelegatesEverything() throws Exception {
        List<String> log = new ArrayList<>();
        DagNode real = new DagNode() {
            @Override
            public String name() {
                return "test_scope";
            }

            @Override
            public String agentId() {
                return "test-scope-v1";
            }

            @Override
            public Map<String, Object> execute(Map<String, Object> input) {
                log.add("one-arg");
                return input;
            }

            @Override
            public Map<String, Object> execute(Map<String, Object> input, NodeEventSink sink) {
                log.add("sink=" + (sink != null));
                sink.emit("第 1/2 批");
                return input;
            }
        };
        sessionRowStartsAt("diff_extract");
        NodeEventSink sink = s -> log.add("emit:" + s);

        List<DagNode> wrapped = MergeAnalysisService.withCurrentNode(List.of(real), 42L, sessionRepository);

        assertThat(wrapped.get(0).name()).isEqualTo("test_scope");
        assertThat(wrapped.get(0).agentId()).isEqualTo("test-scope-v1");
        Map<String, Object> in = Map.of("a", 1);
        assertThat(wrapped.get(0).execute(in, sink)).isSameAs(in);
        assertThat(log).containsExactly("sink=true", "emit:第 1/2 批");
        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository).update(saved.capture());
        assertThat(saved.getValue().getCurrentNode()).isEqualTo("test_scope");
        assertThat(saved.getValue().getStatus()).isEqualTo(SessionStatus.RUNNING);

        // 不带过程消息通道的旧入口：先登记当前节点，再交给真正的节点的一参数入口
        assertThat(wrapped.get(0).execute(in)).isSameAs(in);
        assertThat(log.get(2)).isEqualTo("one-arg");
    }

    @Test
    @DisplayName("没有节点时原样返回；节点抛错时异常照常往上抛（当前节点已经登记）")
    void emptyListAndFailures() {
        List<DagNode> empty = List.of();
        assertThat(MergeAnalysisService.withCurrentNode(empty, 1L, sessionRepository)).isSameAs(empty);
        assertThat(MergeAnalysisService.withCurrentNode(null, 1L, sessionRepository)).isNull();

        sessionRowStartsAt("diff_extract");
        List<DagNode> wrapped = MergeAnalysisService.withCurrentNode(
                List.of(new RecordingNode("impact_analysis", new ArrayList<>(), new IllegalArgumentException("boom"))),
                42L, sessionRepository);

        assertThrows(IllegalArgumentException.class, () -> wrapped.get(0).execute(Map.of()));
        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository).update(saved.capture());
        assertThat(saved.getValue().getCurrentNode()).isEqualTo("impact_analysis");
    }

    @Test
    @DisplayName("驳回后重跑：同样随阶段更新")
    void rerunAlsoUpdatesCurrentNode() {
        List<String> executed = new ArrayList<>();
        service = serviceWith(new RecordingNode("impact_analysis", executed), new RecordingNode("test_scope", executed));
        sessionRowStartsAt("test_scope");
        executorRunsNodesInOrder();

        service.rerunFromNode(42L, "impact_analysis");

        // 当前节点已经是 test_scope：第一个节点先把它改成 impact_analysis，最后一个节点再改回 test_scope
        ArgumentCaptor<AgentSession> saved = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionRepository, org.mockito.Mockito.times(2)).update(saved.capture());
        assertThat(saved.getAllValues()).extracting(AgentSession::getCurrentNode)
                .containsExactly("impact_analysis", "test_scope");
        assertThat(executed).containsExactly("impact_analysis", "test_scope");
    }
}
