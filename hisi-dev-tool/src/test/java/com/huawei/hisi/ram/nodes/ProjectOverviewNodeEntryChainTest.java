package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.CallTreeNode;
import com.huawei.hisi.ram.kg.dto.Entry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 最终轮 #16（2026-12-20）：项目现状的「核心调用链」以前只从关键词检索到的方法展开，没有问题时用的是固定关键词，
 * 业务上最核心的接口一条都取不到，模型还会建议补一个代码里早就有的校验。现在按入口重要度取样、图谱直接展开写进报告，
 * 模型每条建议都要给依据。仓库用临时目录搭（{@link SourceRepoFixture}），图谱与模型是假的。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ProjectOverviewNode 核心入口调用链取样")
class ProjectOverviewNodeEntryChainTest {

    @TempDir
    Path repo;

    @Mock
    KgMcpClient kg;
    @Mock
    AgentLlmClient llm;
    @Mock
    ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider;

    private ProjectOverviewNode node() {
        return new ProjectOverviewNode(kg, new ProjectOverviewLlmClient(llm), checkpointProvider);
    }

    private static Entry http(String cls, String method, String verb, String path) {
        return new Entry(cls + "#" + method, cls, method, "HTTP", null, null, verb + " " + path, verb, path);
    }

    private static Entry of(String type, String cls, String method) {
        return new Entry(cls + "#" + method, cls, method, type, null, null, null, null, null);
    }

    private static CallTreeNode node(String cls, String method, CallTreeNode... children) {
        return new CallTreeNode(null, cls, method, 0, List.of(children));
    }

    /** 关键词检索一无所获；每个入口的下游都是「自己 → 一个仓库方法」，只有订单创建那条是三层。 */
    private void graphReturns(List<Entry> entries) {
        when(kg.entryPoints(anyList(), anyString())).thenReturn(entries);
        when(kg.bridgeStats(anyList())).thenReturn(BridgeStats.builder().build());
        when(kg.classSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.hybridSearch(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(kg.rootEntries(any(), any(), anyList())).thenReturn(List.of());
        when(kg.calleesTree(anyString(), anyString(), anyList(), anyInt())).thenAnswer(inv ->
                node(inv.getArgument(0), inv.getArgument(1), node("repo." + inv.getArgument(0) + "Repo", "save")));
        when(kg.calleesTree(eq("com.x.web.OrderController"), eq("create"), anyList(), anyInt())).thenReturn(
                node("com.x.web.OrderController", "create",
                        node("com.x.web.OrderService", "create",
                                node("com.x.web.OrderRepository", "save"),
                                node("com.x.web.OrderRepository", "existsActive"))));
    }

    private void modelAnswers(Map<String, Object> report) {
        when(llm.isAvailable()).thenReturn(true);
        when(llm.completeJson(anyString(), anyString(), anyInt())).thenReturn(report);
    }

    @SuppressWarnings("unchecked")
    private static List<String> labels(Map<String, Object> out) {
        return ((List<Map<String, Object>>) out.get("entry_chains")).stream().map(c -> (String) c.get("label")).toList();
    }

    @Test
    @DisplayName("入口重要度：对外接口在前、接口多的类在前，各类轮流（先每个类出一条、再出第二条）；Feign 客户端排在所有类之后")
    void entriesAreRankedByImportance() {
        Entry a1 = http("A", "create", "POST", "/a");
        Entry a2 = http("A", "list", "GET", "/a");
        Entry a3 = http("A", "cancel", "POST", "/a/1");
        Entry b1 = http("B", "get", "GET", "/b");
        Entry job = of("SCHEDULED", "Job", "run");
        Entry client = new Entry("c", "Client", "query", "FEIGN_CLIENT", null, null, "GET /x", "GET", "/x");
        Entry unknownWithVerb = new Entry("u", "U", "handle", null, null, null, "GET /u", "GET", "/u");

        List<Entry> ranked = ProjectOverviewNode.rankEntries(List.of(job, client, b1, a1, a2, a3, unknownWithVerb));

        assertThat(ranked).containsExactly(a1, b1, unknownWithVerb, job, a2, a3, client);
    }

    @Test
    @DisplayName("入口标签：HTTP 写动词和路径；旧数据只有入口键的从入口键拆；其它入口写类型")
    void entryLabelsNameTheEndpoint() {
        assertThat(ProjectOverviewNode.entryLabel(http("a.b.BookingController", "create", "post", "/api/bookings")))
                .isEqualTo("POST /api/bookings（BookingController#create）");
        assertThat(ProjectOverviewNode.entryLabel(new Entry("e", "a.b.RoomController", "list", "HTTP",
                null, null, "GET /api/rooms", null, null)))
                .isEqualTo("GET /api/rooms（RoomController#list）");
        assertThat(ProjectOverviewNode.entryLabel(new Entry("e", "a.b.PayClient", "pay", "FEIGN_CLIENT",
                null, null, "pay|POST /pay", null, null)))
                .isEqualTo("POST /pay（PayClient#pay）");
        assertThat(ProjectOverviewNode.entryLabel(of("SCHEDULED", "a.b.NightlyJob", "run")))
                .isEqualTo("SCHEDULED NightlyJob#run");
        assertThat(ProjectOverviewNode.entryLabel(new Entry("e", null, null, "MQ", null, null, null, null, null)))
                .isEqualTo("MQ ?#?");
    }

    @Test
    @DisplayName("调用树按预算写：最多三层、每层最多四个子节点、整棵树有行数上限，超出的报个数")
    void chainLinesStayWithinBudget() {
        List<CallTreeNode> many = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            many.add(node("S", "m" + i,
                    node("R", "a" + i, node("D", "x" + i), node("D", "y" + i)),
                    node("R", "b" + i, node("D", "z" + i))));
        }
        CallTreeNode tree = node("Controller", "create", many.toArray(new CallTreeNode[0]));

        String lines = ProjectOverviewNode.chainLines(new ProjectOverviewNode.EntryChain("x", tree));

        List<String> rows = lines.lines().toList();
        // 根 + 4 个子节点 × 每个最多 4 行 = 21 行正文，再加一行省略说明
        assertThat(rows).hasSize(ProjectOverviewNode.CHAIN_MAX_LINES + 1);
        assertThat(rows.get(0)).isEqualTo("- Controller#create");
        assertThat(rows.get(1)).isEqualTo("  - S#m0");
        assertThat(rows.get(2)).isEqualTo("    - R#a0");
        assertThat(rows.get(3)).isEqualTo("      - D#x0");
        assertThat(rows).noneMatch(row -> row.contains("S#m4"));
        int total = ProjectOverviewNode.treeSize(tree);
        assertThat(rows.get(rows.size() - 1))
                .isEqualTo("  - …（另有 " + (total - ProjectOverviewNode.CHAIN_MAX_LINES) + " 个下游方法没有列出）");
    }

    @Test
    @DisplayName("核心调用链从最重要的入口展开并原样写进报告；已不存在的类不占名额；Feign 客户端排最后；建议都带依据")
    void coreChainsAreSampledFromImportantEntries() throws Exception {
        SourceRepoFixture.build(repo);
        List<Entry> entries = new ArrayList<>(List.of(
                http("com.x.web.OrderController", "create", "POST", "/api/orders"),
                http("com.x.web.OrderController", "list", "GET", "/api/orders"),
                http("com.x.web.OrderController", "cancel", "POST", "/api/orders/{id}/cancel"),
                http("com.x.web.GoodsController", "detail", "GET", "/api/goods/{id}"),
                http("com.x.web.CleanController", "clean", "DELETE", "/clean"),
                of("SCHEDULED", "com.x.web.AnnotatedEndpoint", "scheduled"),
                of("SCHEDULED", "com.x.web.Outer$Inner", "run"),
                of("FEIGN_CLIENT", "com.x.web.OrderService", "call")));
        // 图谱里所属的类已经删掉的入口：5 个，是「接口最多」的类，但过滤之后不参与取样
        for (int i = 0; i < 5; i++) {
            entries.add(http("com.x.web.GoneController", "g" + i, "GET", "/gone/" + i));
        }
        graphReturns(entries);
        modelAnswers(Map.of(
                "markdown_report", "## 模型写的报告",
                "recommendations", List.of(
                        Map.of("topic", "核对下单链路", "detail", "见订单创建调用链", "basis", "核心入口调用链 POST /api/orders"),
                        Map.of("topic", "补幂等", "detail", "重复提交会重复下单"))));

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        // 取样顺序：接口最多的订单控制器排第一，其余类各出一条（同级保持图谱原顺序），再出订单的第二条；
        // 订单的第三条和 Feign 客户端排在后面，名额（6）用完就没取
        assertThat(labels(out)).containsExactly(
                "POST /api/orders（OrderController#create）",
                "GET /api/goods/{id}（GoodsController#detail）",
                "DELETE /clean（CleanController#clean）",
                "SCHEDULED AnnotatedEndpoint#scheduled",
                "SCHEDULED Outer$Inner#run",
                "GET /api/orders（OrderController#list）");
        // 图谱里已不存在的类：过滤之后才取样，不为它展开调用树
        verify(kg, never()).calleesTree(eq("com.x.web.GoneController"), anyString(), anyList(), anyInt());

        // 报告：调用链在模型正文之前，三层缩进
        String report = (String) out.get("markdown_report");
        assertThat(report)
                .startsWith("> **数据新鲜度**：")
                .contains("## 核心入口调用链")
                .contains("**POST /api/orders（OrderController#create）**")
                .contains("- OrderController#create\n  - OrderService#create\n    - OrderRepository#save\n    - OrderRepository#existsActive")
                .contains("## 模型写的报告");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chains = (List<Map<String, Object>>) out.get("entry_chains");
        assertThat(chains.get(0)).containsEntry("size", 4).containsEntry("methodName", "create");

        // 提示词：入口带动词和路径，调用链三层都给模型看，规则要求建议给依据
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llm).completeJson(system.capture(), user.capture(), anyInt());
        assertThat(system.getValue()).contains("建议必须有依据");
        assertThat(user.getValue())
                .contains("HTTP: com.x.web.OrderController#create  POST /api/orders")
                .contains("## 核心入口调用链（按入口重要度取样，报告里已原样列出）")
                .contains("入口 POST /api/orders（OrderController#create）\n- OrderController#create\n")
                // 入口（0 级）→ 订单服务（1 级）→ 仓库（2 级）：两层缩进都在提示词里
                .contains("    - OrderRepository#existsActive")
                .doesNotContain("HTTP: com.x.web.GoneController");

        // 建议：模型给了依据的原样保留，没给的如实写没给
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recs = (List<Map<String, Object>>) out.get("recommendations");
        assertThat(recs.get(0)).containsEntry("basis", "核心入口调用链 POST /api/orders");
        assertThat(recs.get(1)).containsEntry("basis", ProjectOverviewLlmClient.NO_BASIS);
    }

    @Test
    @DisplayName("模型把「依据：」写进 basis 的去掉这两个字（页面和 markdown 里自己会加）；别的开头不动")
    void leadingBasisPrefixIsStripped() {
        graphReturns(List.of(http("com.x.web.OrderController", "create", "POST", "/api/orders")));
        modelAnswers(Map.of(
                "markdown_report", "## 模型写的报告",
                "recommendations", List.of(
                        Map.of("topic", "A", "detail", "d", "basis", "依据：核心入口调用链 POST /api/orders"),
                        Map.of("topic", "B", "detail", "d", "basis", "  依据 核心入口调用链 POST /api/orders "),
                        Map.of("topic", "C", "detail", "d", "basis", "   "),
                        Map.of("topic", "D", "detail", "d", "basis", "根据入口清单，没有 Feign 客户端"))));

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recs = (List<Map<String, Object>>) out.get("recommendations");
        assertThat(recs.get(0)).containsEntry("basis", "核心入口调用链 POST /api/orders");
        assertThat(recs.get(1)).containsEntry("basis", "核心入口调用链 POST /api/orders");
        assertThat(recs.get(2)).containsEntry("basis", ProjectOverviewLlmClient.NO_BASIS);
        assertThat(recs.get(3)).containsEntry("basis", "根据入口清单，没有 Feign 客户端");
    }

    @Test
    @DisplayName("入口类少时各类轮着取到名额用完；展开调用树的总次数不超过上限")
    void entriesAreTakenRoundRobinUpToTheBudget() throws Exception {
        SourceRepoFixture.build(repo);
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            entries.add(http("com.x.web.OrderController", "m" + i, "GET", "/o/" + i));
        }
        for (int i = 0; i < 5; i++) {
            entries.add(http("com.x.web.GoodsController", "g" + i, "GET", "/g/" + i));
        }
        graphReturns(entries);
        modelAnswers(Map.of("markdown_report", "报告"));

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        assertThat(labels(out)).containsExactly(
                "GET /o/0（OrderController#m0）", "GET /g/0（GoodsController#g0）",
                "GET /o/1（OrderController#m1）", "GET /g/1（GoodsController#g1）",
                "GET /o/2（OrderController#m2）", "GET /g/2（GoodsController#g2）");
        verify(kg, atMost(ProjectOverviewNode.MAX_ENTRY_CHAINS)).calleesTree(anyString(), anyString(), anyList(), anyInt());
    }

    @Test
    @DisplayName("图谱里展开不出调用关系：报告里没有调用链一节，也不写「无数据」占位")
    void noChainsNoSection() throws Exception {
        SourceRepoFixture.build(repo);
        when(kg.entryPoints(anyList(), anyString()))
                .thenReturn(List.of(http("com.x.web.OrderController", "list", "GET", "/api/orders")));
        when(kg.bridgeStats(anyList())).thenReturn(BridgeStats.builder().build());
        when(kg.calleesTree(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new CallTreeNode(null, "com.x.web.OrderController", "list", 0, List.of()));
        modelAnswers(Map.of("markdown_report", "报告"));

        Map<String, Object> out = node().execute(Map.of("projectPath", repo.toString()));

        assertThat((String) out.get("markdown_report")).doesNotContain("核心入口调用链").endsWith("报告");
        assertThat(out.get("entry_chains")).isEqualTo(List.of());
    }
}
