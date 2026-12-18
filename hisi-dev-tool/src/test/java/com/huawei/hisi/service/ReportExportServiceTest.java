package com.huawei.hisi.service;

import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * ReportExportService 单元测试
 * 
 * 测试 RAM Session 导出为 Markdown 的功能
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReportExportService 测试")
class ReportExportServiceTest {

    @Mock
    private LogAnalysisRepository logAnalysisRepository;

    @Mock
    private AgentSessionRepository sessionRepository;

    @Mock
    private AgentEventRepository eventRepository;

    @InjectMocks
    private ReportExportService reportExportService;

    private String testUuid;
    private long testBackendId;
    private AgentSession testSession;

    @BeforeEach
    void setUp() {
        testUuid = UUID.randomUUID().toString();
        testBackendId = 42L;
        
        testSession = AgentSession.builder()
                .id(testBackendId)
                .uuid(testUuid)
                .userId("test-user")
                .status(SessionStatus.DONE)
                .currentNode("tech_plan")
                .stepCount(5)
                .intent("实现用户登录功能")
                .projectPaths("[\"/project/login\"]")
                .sessionType(SessionType.DEMAND)
                .createdAt(System.currentTimeMillis() / 1000L)
                .updatedAt(System.currentTimeMillis() / 1000L)
                .build();
    }

    @Test
    @DisplayName("exportRamSessionAsMd - 正常导出包含基本信息")
    void exportRamSessionAsMd_shouldContainBasicInfo() {
        // Arrange
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(testSession));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of());

        // Act
        String result = reportExportService.exportRamSessionAsMd(testUuid);

        // Assert
        assertThat(result).contains("# RAM 需求分析会话");
        assertThat(result).contains(testUuid);
        assertThat(result).contains("test-user");
        assertThat(result).contains("DONE");
        assertThat(result).contains("实现用户登录功能");
    }

    @Test
    @DisplayName("exportRamSessionAsMd - 包含事件历史")
    void exportRamSessionAsMd_shouldContainEventHistory() {
        // Arrange
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(testSession));
        
        AgentEvent event1 = AgentEvent.builder()
                .id(1L)
                .sessionId(testBackendId)
                .seq(1L)
                .type(EventType.USER_MSG)
                .payload("{\"text\":\"请帮我分析登录功能\"}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent event2 = AgentEvent.builder()
                .id(2L)
                .sessionId(testBackendId)
                .seq(2L)
                .type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"clarify\",\"output\":{\"questions\":[\"需要什么认证方式\"]}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent event3 = AgentEvent.builder()
                .id(3L)
                .sessionId(testBackendId)
                .seq(3L)
                .type(EventType.ASSISTANT_DELTA)
                .payload("{\"text\":\"分析完成\"}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(event1, event2, event3));

        // Act
        String result = reportExportService.exportRamSessionAsMd(testUuid);

        // Assert
        assertThat(result).contains("## 事件历史");
        assertThat(result).contains("USER_MSG");
        assertThat(result).contains("CHECKPOINT");
        assertThat(result).contains("ASSISTANT_DELTA");
        assertThat(result).contains("clarify");
    }

    @Test
    @DisplayName("exportRamSessionAsMd - Session不存在时抛出异常")
    void exportRamSessionAsMd_shouldThrowWhenSessionNotFound() {
        // Arrange
        when(sessionRepository.findByUuid("non-existent-uuid")).thenReturn(Optional.empty());

        // Act & Assert
        assertThatThrownBy(() -> reportExportService.exportRamSessionAsMd("non-existent-uuid"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("会话不存在");
    }

    @Test
    @DisplayName("exportRamSessionAsMd - 包含澄清问答记录")
    void exportRamSessionAsMd_shouldContainClarifyRecords() {
        // Arrange
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(testSession));
        
        AgentEvent clarifyReq = AgentEvent.builder()
                .id(1L)
                .sessionId(testBackendId)
                .seq(1L)
                .type(EventType.CLARIFY_REQ)
                .payload("{\"questions\":[\"是否需要JWT认证?\",\"密码加密方式?\"]}")
                .clarifyRoundNo(1)
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent clarifyRes = AgentEvent.builder()
                .id(2L)
                .sessionId(testBackendId)
                .seq(2L)
                .type(EventType.CLARIFY_RES)
                .payload("{\"answers\":{\"q1\":\"需要JWT\",\"q2\":\"bcrypt加密\"}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(clarifyReq, clarifyRes));

        // Act
        String result = reportExportService.exportRamSessionAsMd(testUuid);

        // Assert
        assertThat(result).contains("CLARIFY_REQ");
        assertThat(result).contains("CLARIFY_RES");
    }

    @Test
    @DisplayName("exportRamSessionAsMd - 包含CHECKPOINT输出")
    void exportRamSessionAsMd_shouldContainCheckpointOutputs() {
        // Arrange
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(testSession));
        
        AgentEvent checkpoint = AgentEvent.builder()
                .id(1L)
                .sessionId(testBackendId)
                .seq(10L)
                .type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"impact\",\"output\":{\"affectedFiles\":[\"LoginController.java\",\"AuthService.java\"]}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(checkpoint));

        // Act
        String result = reportExportService.exportRamSessionAsMd(testUuid);

        // Assert
        assertThat(result).contains("CHECKPOINT");
        assertThat(result).contains("impact");
        assertThat(result).contains("LoginController.java");
    }
    // ========== MergeAnalysis Export Tests ==========

    @Test
    @DisplayName("exportMergeReportAsMd - 正常导出包含基本信息")
    void exportMergeReportAsMd_shouldContainBasicInfo() {
        // Arrange
        AgentSession mergeSession = AgentSession.builder()
                .id(testBackendId)
                .uuid(testUuid)
                .userId("merge-analysis")
                .status(SessionStatus.DONE)
                .currentNode("test_scope")
                .stepCount(3)
                .intent("合入分析: feature/login -> main")
                .projectPaths("/project/hisi-dev-tool")
                .sourceBranch("feature/login")
                .targetBranch("main")
                .createdAt(System.currentTimeMillis() / 1000L)
                .updatedAt(System.currentTimeMillis() / 1000L)
                .build();
        
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of());

        // Act
        String result = reportExportService.exportMergeReportAsMd(testUuid);

        // Assert
        assertThat(result).contains("# 合入分析报告");
        assertThat(result).contains(testUuid);
        assertThat(result).contains("/project/hisi-dev-tool");
        assertThat(result).contains("feature/login");
        assertThat(result).contains("main");
        assertThat(result).contains("DONE");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - Session不存在时抛出异常")
    void exportMergeReportAsMd_shouldThrowWhenSessionNotFound() {
        // Arrange
        when(sessionRepository.findByUuid("non-existent-uuid")).thenReturn(Optional.empty());

        // Act & Assert
        assertThatThrownBy(() -> reportExportService.exportMergeReportAsMd("non-existent-uuid"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("会话不存在");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 包含分析阶段事件")
    void exportMergeReportAsMd_shouldContainAnalysisEvents() {
        // Arrange
        AgentSession mergeSession = AgentSession.builder()
                .id(testBackendId)
                .uuid(testUuid)
                .userId("merge-analysis")
                .status(SessionStatus.DONE)
                .currentNode("test_scope")
                .stepCount(3)
                .intent("合入分析: feature/login -> main")
                .projectPaths("/project/hisi-dev-tool")
                .sourceBranch("feature/login")
                .targetBranch("main")
                .createdAt(System.currentTimeMillis() / 1000L)
                .updatedAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent diffEvent = AgentEvent.builder()
                .id(1L)
                .sessionId(testBackendId)
                .seq(1L)
                .type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"diff_extract\",\"output\":{\"totalFiles\":5,\"totalAdditions\":120,\"totalDeletions\":30}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent impactEvent = AgentEvent.builder()
                .id(2L)
                .sessionId(testBackendId)
                .seq(2L)
                .type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"impact_analysis\",\"output\":{\"affectedEntryPoints\":3,\"riskLevel\":\"medium\"}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        AgentEvent testScopeEvent = AgentEvent.builder()
                .id(3L)
                .sessionId(testBackendId)
                .seq(3L)
                .type(EventType.CHECKPOINT)
                .payload("{\"nodeName\":\"test_scope\",\"output\":{\"testCaseCount\":8}}")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(diffEvent, impactEvent, testScopeEvent));

        // Act
        String result = reportExportService.exportMergeReportAsMd(testUuid);

        // Assert
        assertThat(result).contains("## 分析过程");
        assertThat(result).contains("diff_extract");
        assertThat(result).contains("impact_analysis");
        assertThat(result).contains("test_scope");
        // 旧格式的事件（结果直接挂在 output 下）也按人能读的样子写出来，不再把原始 JSON 倒进报告
        assertThat(result).contains("**改动规模:** 5 个文件，+120 / -30");
        assertThat(result).contains("**合并冲突:** 这次分析没有做冲突判定");
        assertThat(result).contains("**风险等级:** medium");
        assertThat(result).contains("- **CHECKPOINT**（节点 diff_extract，结果见下方「分析过程」）");
        assertThat(result).doesNotContain("\"nodeName\"");
        assertThat(result).doesNotContain("totalFiles");
        assertThat(result).doesNotContain("affectedEntryPoints");
    }

    private AgentEvent mergeEvent(long seq, EventType type, String payload) {
        return AgentEvent.builder()
                .id(seq)
                .sessionId(testBackendId)
                .seq(seq)
                .type(type)
                .payload(payload)
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
    }

    private AgentSession mergeSession() {
        return AgentSession.builder()
                .id(testBackendId)
                .uuid(testUuid)
                .userId("merge-analysis")
                .status(SessionStatus.DONE)
                .currentNode("test_scope")
                .stepCount(4)
                .intent("合入分析: feature/login -> main")
                .projectPaths("/project/hisi-dev-tool")
                .sourceBranch("feature/login")
                .targetBranch("main")
                .createdAt(System.currentTimeMillis() / 1000L)
                .updatedAt(System.currentTimeMillis() / 1000L)
                .build();
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 结论摘要排在最前；冲突结论、被移除的接口、过滤掉的过期入口都写进报告；补丁正文和原始 JSON 不进报告")
    void exportMergeReportAsMd_rendersHeadFactsWithoutRawJsonOrPatches() {
        String conflict = "\"mergeConflict\":{\"status\":\"CONFLICT\",\"conflictCount\":1,"
                + "\"conflictFiles\":[\"svc/Login.java\"],\"summary\":\"有 1 个文件冲突\"}";
        List<AgentEvent> events = List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"diff_extract\",\"output\":{\"diffResult\":{"
                        + "\"sourceBranch\":\"feature/login\",\"targetBranch\":\"main\",\"mergeBase\":\"a1b2c3\","
                        + "\"totalFiles\":2,\"totalAdditions\":120,\"totalDeletions\":30," + conflict + ","
                        + "\"files\":[{\"filePath\":\"svc/Login.java\",\"changeType\":\"MODIFY\",\"additions\":100,\"deletions\":30,\"patch\":\"@@ -1,3 +1,9 @@ PATCH_BODY_MARKER\"},"
                        + "{\"filePath\":\"svc/New.java\",\"changeType\":\"ADD\",\"additions\":20,\"deletions\":0,\"patch\":\"@@ PATCH_BODY_MARKER\"}]}}}"),
                mergeEvent(2, EventType.CHECKPOINT, "{\"nodeName\":\"impact_analysis\",\"output\":{\"impactResult\":{"
                        + "\"riskLevel\":\"HIGH\",\"businessImpactSummary\":\"登录链路受影响\","
                        + "\"reportHeader\":[\"数据新鲜度：图谱构建于 2026-11-01\",\"合并冲突：有 1 个文件冲突\","
                        + "\"将被移除的接口：1 个（所属的类被这次合并删除：OldController）\",\"图谱过期：2 个受影响入口因此被过滤\"],"
                        + conflict + ","
                        + "\"freshnessSummary\":\"图谱构建于 2026-11-01，图谱落后于代码\",\"staleEntryPointsFiltered\":2,"
                        + "\"staleEntryPointExamples\":[\"OldController.list GET /old/list\"],"
                        + "\"removedEntryCount\":1,\"removedEntryNote\":\"这些接口合并后不复存在\","
                        + "\"removedEntryPoints\":[{\"entryType\":\"HTTP\",\"className\":\"com.a.OldController\",\"methodName\":\"list\",\"httpMethod\":\"GET\",\"urlPattern\":\"/old/list\"}],"
                        + "\"affectedEntryPoints\":[{\"entryType\":\"HTTP\",\"className\":\"com.a.LoginController\",\"methodName\":\"login\","
                        + "\"httpMethod\":\"POST\",\"urlPattern\":\"/login\",\"serviceName\":\"hisi-dev-tool\"}]}}}"),
                mergeEvent(3, EventType.NODE_DELTA, "正在分析第 1 批"),
                mergeEvent(4, EventType.CHECKPOINT, "{\"nodeName\":\"test_scope\",\"output\":{\"testScopeResult\":{\"groups\":[],\"regressionSuggestions\":[]}}}"));
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession()));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(events);

        String result = reportExportService.exportMergeReportAsMd(testUuid);

        // 结论摘要在基本信息之后、分析过程之前
        int head = result.indexOf("## 结论摘要");
        assertThat(head).isGreaterThan(result.indexOf("## 基本信息"));
        assertThat(head).isLessThan(result.indexOf("## 分析过程"));
        assertThat(result).contains("- 合并冲突：有 1 个文件冲突");
        assertThat(result).contains("- 将被移除的接口：1 个（所属的类被这次合并删除：OldController）");

        // 差异：规模、对比基线、冲突文件、按改动类型列文件
        assertThat(result).contains("**改动规模:** 2 个文件，+120 / -30");
        assertThat(result).contains("**对比基线（共同祖先）:** `a1b2c3`");
        assertThat(result).contains("**合并冲突:** 有 1 个文件冲突\n  - `svc/Login.java`");
        assertThat(result).contains("- 修改（1 个）\n  - `svc/Login.java`（+100 / -30）");
        assertThat(result).contains("- 新增（1 个）\n  - `svc/New.java`（+20 / -0）");

        // 影响面：新鲜度、过滤掉的过期入口、被移除的接口
        assertThat(result).contains("**数据新鲜度:** 图谱构建于 2026-11-01，图谱落后于代码");
        assertThat(result).contains("**已过滤的过期入口:** 2 个");
        assertThat(result).contains("OldController.list GET /old/list");
        assertThat(result).contains("**将被移除的接口（共 1 个）:** 这些接口合并后不复存在");
        assertThat(result).contains("- [HTTP] com.a.OldController.list `GET /old/list`");
        assertThat(result).contains("  - [HTTP] com.a.LoginController.login `POST /login`");

        // 进度消息本来就给人看，照旧带出来；补丁正文和原始 JSON 不进报告
        assertThat(result).contains("- **NODE_DELTA**: `正在分析第 1 批`");
        assertThat(result).doesNotContain("PATCH_BODY_MARKER");
        assertThat(result).doesNotContain("\"nodeName\"");
        assertThat(result).doesNotContain("\"impactResult\"");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 无冲突 / 无法判定 / 旧会话没有新字段")
    void exportMergeReportAsMd_rendersOtherConflictVerdictsAndOldSessions() {
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession()));

        // 无冲突
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"diff_extract\",\"output\":{\"diffResult\":{\"totalFiles\":1,"
                        + "\"mergeConflict\":{\"status\":\"NONE\",\"conflictCount\":0,\"conflictFiles\":[],\"summary\":\"无冲突\"},\"files\":[]}}}")));
        String none = reportExportService.exportMergeReportAsMd(testUuid);
        assertThat(none).contains("**合并冲突:** 无冲突");
        assertThat(none).contains("**改动文件:** 无");
        assertThat(none).contains("## 结论摘要\n\n暂无（分析还没有跑到影响面");

        // 无法判定：写明原因
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"diff_extract\",\"output\":{\"diffResult\":{"
                        + "\"mergeConflict\":{\"status\":\"UNKNOWN\",\"conflictCount\":0,\"conflictFiles\":[],\"reason\":\"不是 Git 仓库\"}}}}")));
        assertThat(reportExportService.exportMergeReportAsMd(testUuid)).contains("**合并冲突:** 无法判定：不是 Git 仓库");

        // 旧会话：结果里没有新字段，如实写「这次分析没有做冲突判定」，也不出「被移除的接口」那一节
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"impact_analysis\",\"output\":{\"impactResult\":{"
                        + "\"riskLevel\":\"LOW\",\"affectedEntryPoints\":[]}}}")));
        String old = reportExportService.exportMergeReportAsMd(testUuid);
        assertThat(old).contains("**受影响入口点:** 无");
        assertThat(old).doesNotContain("将被移除的接口");
        assertThat(old).doesNotContain("已过滤的过期入口");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 回归建议按主题归并后按主题列；没做归并的结果按平铺清单列")
    void exportMergeReportAsMd_rendersSuggestionsByTopic() {
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession()));

        // 归并成功：两个主题 3 条 + 平铺清单里多出来的平台兜底说明
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"test_scope\",\"output\":{\"testScopeResult\":{"
                        + "\"groups\":[],\"suggestionsConsolidated\":true,\"suggestionConsolidationNote\":\"已由模型按主题归并：10 条 → 3 条（2 个主题）\","
                        + "\"suggestionTopics\":[{\"topic\":\"认证与鉴权\",\"suggestions\":[\"回归认证与鉴权\"]},"
                        + "{\"topic\":\"交易\",\"suggestions\":[\"回归订单创建\",\"回归订单取消\"]}],"
                        + "\"regressionSuggestions\":[\"回归认证与鉴权\",\"回归订单创建\",\"回归订单取消\",\"9 个入口点模型未在测试组中覆盖\"]}}}")));
        String grouped = reportExportService.exportMergeReportAsMd(testUuid);
        assertThat(grouped).contains("**回归建议（已由模型按主题归并：10 条 → 3 条（2 个主题））:**\n"
                + "- **认证与鉴权**（1 条）\n  - 回归认证与鉴权\n"
                + "- **交易**（2 条）\n  - 回归订单创建\n  - 回归订单取消\n"
                + "- **其他**（1 条）\n  - 9 个入口点模型未在测试组中覆盖\n");

        // 旧结果：没有归并，按平铺清单列
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"test_scope\",\"output\":{\"testScopeResult\":{"
                        + "\"groups\":[],\"regressionSuggestions\":[\"建议甲\",\"建议乙\"]}}}")));
        assertThat(reportExportService.exportMergeReportAsMd(testUuid)).contains("**回归建议:**\n- 建议甲\n- 建议乙\n");

        // 想做归并但没做成：清单照旧，但写明原因
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{\"nodeName\":\"test_scope\",\"output\":{\"testScopeResult\":{"
                        + "\"groups\":[],\"suggestionsConsolidated\":false,"
                        + "\"suggestionConsolidationNote\":\"归并后的条数没有减少，保留归并前的清单\","
                        + "\"regressionSuggestions\":[\"建议甲\",\"建议乙\"]}}}")));
        assertThat(reportExportService.exportMergeReportAsMd(testUuid))
                .contains("**回归建议:**\n（归并后的条数没有减少，保留归并前的清单）\n- 建议甲\n- 建议乙\n");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 事件历史里 NODE_START / NODE_COMPLETE / NODE_DELTA 按人话写，不把原始 JSON 倒进报告")
    void exportMergeReportAsMd_rendersProgressEventsAsText() {
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession()));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.NODE_START, "{\"nodeName\":\"diff_extract\"}"),
                mergeEvent(2, EventType.NODE_COMPLETE, "{\"nodeName\":\"diff_extract\"}"),
                mergeEvent(3, EventType.NODE_DELTA, "{\"nodeName\":\"test_scope\",\"message\":\"测试范围：共 149 个受影响入口点\"}"),
                mergeEvent(4, EventType.NODE_DELTA, "进度消息原文")));

        String result = reportExportService.exportMergeReportAsMd(testUuid);

        assertThat(result).contains("- **NODE_START**（节点 diff_extract）");
        assertThat(result).contains("- **NODE_COMPLETE**（节点 diff_extract）");
        assertThat(result).contains("- **NODE_DELTA**：测试范围：共 149 个受影响入口点");
        assertThat(result).contains("- **NODE_DELTA**: `进度消息原文`");
        assertThat(result).doesNotContain("\"nodeName\"");
    }

    @Test
    @DisplayName("exportMergeReportAsMd - 检查点解析不了时写明有几条，不静默丢掉")
    void exportMergeReportAsMd_reportsUnparsableCheckpoints() {
        when(sessionRepository.findByUuid(testUuid)).thenReturn(Optional.of(mergeSession()));
        when(eventRepository.findBySessionId(testBackendId)).thenReturn(List.of(
                mergeEvent(1, EventType.CHECKPOINT, "{not json")));

        String result = reportExportService.exportMergeReportAsMd(testUuid);

        assertThat(result).contains("## 分析过程\n\n暂无分析结果");
        assertThat(result).contains("有 1 条检查点解析失败");
        assertThat(result).contains("- **CHECKPOINT**（节点 -，结果见下方「分析过程」）");
    }

    // ========== LogAnalysis Export Tests ==========

    @Test
    @DisplayName("exportLogReportAsMd - 报告不存在时抛出异常")
    void exportLogReportAsMd_shouldThrowWhenReportNotFound() {
        // Arrange
        Long nonExistentId = 99999L;
        when(logAnalysisRepository.findById(nonExistentId)).thenReturn(null);

        // Act & Assert
        assertThatThrownBy(() -> reportExportService.exportLogReportAsMd(nonExistentId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("报告不存在");
    }

    @Test
    @DisplayName("exportLogReportsAsZip - 空结果返回空ZIP")
    void exportLogReportsAsZip_emptyResults_returnsEmptyZip() throws Exception {
        // Arrange
        LocalDateTime startTime = LocalDateTime.of(2024, 1, 1, 0, 0);
        LocalDateTime endTime = LocalDateTime.of(2024, 1, 2, 0, 0);
        when(logAnalysisRepository.findByCreatedAtBetween(startTime, endTime)).thenReturn(List.of());

        // Act
        byte[] result = reportExportService.exportLogReportsAsZip(startTime, endTime);

        // Assert
        assertThat(result).isNotNull();
        assertThat(result.length).isGreaterThan(0); // ZIP 结构本身有最小大小

        // 验证可以解析为 ZIP（没有文件条目）
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(result))) {
            java.util.zip.ZipEntry entry = zis.getNextEntry();
            assertThat(entry).isNull(); // 空 ZIP 没有任何条目
        }
    }
}
