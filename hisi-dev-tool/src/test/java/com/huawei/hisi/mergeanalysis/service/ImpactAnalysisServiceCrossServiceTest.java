package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 合入影响面的跨服务：改了 user-service 的 UserService，order-service 里隔着 Feign 调进来的入口也算受影响，
 * 并带出所属服务、HTTP 动词与路径；同一方法的 HTTP 入口与契约入口按方法去重。
 */
@DisplayName("合入影响分析：跨服务影响面")
class ImpactAnalysisServiceCrossServiceTest {

    static final String USER = "C:/p/user-service", ORDER = "C:/p/order-service";
    static final String CLASS = "com.demo.user.UserService";

    @Test
    @DisplayName("别的微服务的入口被带出来并标为跨服务；当前项目的服务排在最前；上游调用者来自别的服务时边标 CROSS_SERVICE")
    void crossServiceEntriesAndCallers() {
        KgMcpClient kg = mock(KgMcpClient.class);
        AgentLlmClient llm = mock(AgentLlmClient.class);
        when(llm.isAvailable()).thenReturn(false);
        Neo4jApiClientNodeRepository apiClientRepo = mock(Neo4jApiClientNodeRepository.class);
        when(apiClientRepo.findFrontendCallersByEntryIds(anyList())).thenReturn(List.of(
                new Neo4jApiClientNodeRepository.FrontendCallerRow(
                        USER + ":com.demo.user.UserController.getUser.1", "c1", "/uc/users/${id}",
                        "src/api/user.ts", "UserList", "C:/p/web", "EXACT")));
        ImpactAnalysisService svc = new ImpactAnalysisService(kg, llm, apiClientRepo, true);

        when(kg.entriesAffectingClass(eq(CLASS), anyList(), eq(true))).thenReturn(List.of(
                // user-service 自己的入口：同一个方法既有 HTTP 入口又登记了 Feign 契约
                entry(USER + ":com.demo.user.UserController.getUser.1", "com.demo.user.UserController", "getUser",
                        "HTTP", USER, "user-service", "GET /uc/users/{id}", "GET", "/uc/users/{}"),
                entry(USER + ":com.demo.user.UserController.getUser.1", "com.demo.user.UserController", "getUser",
                        "FEIGN_CLIENT", USER, "user-service", "FEIGN:com.demo.api.UserApi.getUser(java.lang.Long)", null, null),
                // order-service 隔着 Feign 调进来的入口
                entry(ORDER + ":com.demo.order.controller.OrderController.create.9", "com.demo.order.controller.OrderController",
                        "create", "HTTP", ORDER, "order-service", "POST /orders", "POST", "/orders")));
        when(kg.callersOfClass(eq(CLASS), eq(USER), anyInt(), eq(true))).thenReturn(List.of(
                entry(USER + ":com.demo.user.UserController.getUser.1", "com.demo.user.UserController", "getUser", null, USER, null, null, null, null),
                entry(ORDER + ":com.demo.order.service.OrderService.placeOrder.2", "com.demo.order.service.OrderService", "placeOrder", null, ORDER, null, null, null, null)));

        ImpactResult r = svc.analyze(USER, diffWith("src/main/java/com/demo/user/UserService.java"), null);

        assertEquals(2, r.getAffectedEntryPoints().size(), "HTTP 入口与契约入口是同一个端点，只留 HTTP 那条");
        ImpactResult.AffectedEntryPoint own = r.getAffectedEntryPoints().get(0);
        assertEquals("HTTP", own.getEntryType());
        assertEquals("GET", own.getHttpMethod());
        assertEquals("/uc/users/{}", own.getUrlPattern());
        assertEquals("user-service", own.getServiceName());
        assertFalse(Boolean.TRUE.equals(own.getCrossService()));
        ImpactResult.AffectedEntryPoint remote = r.getAffectedEntryPoints().get(1);
        assertEquals("order-service", remote.getServiceName());
        assertEquals("POST /orders", remote.getEntryKey());
        assertEquals("/orders", remote.getUrlPattern());
        assertTrue(remote.getCrossService(), "别的微服务的入口标为跨服务");

        assertEquals(1, r.getCrossServiceEntryCount());
        assertEquals(List.of("user-service", "order-service"), r.getAffectedServices());
        // CALLS_BACKEND：受影响的 HTTP 入口带出前端调用点（带组件与置信度）
        assertEquals(1, r.getAffectedFrontendCallers().size());
        ImpactResult.FrontendCaller fe = r.getAffectedFrontendCallers().get(0);
        assertEquals("/uc/users/${id}", fe.getUrl());
        assertEquals("UserList", fe.getComponentName());
        assertEquals("C:/p/web", fe.getProjectPath());
        assertEquals("EXACT", fe.getConfidence());
        assertEquals(2, r.getCallChainEdges().size());
        assertTrue(r.getCallChainEdges().stream().filter(e -> e.getCallerName().contains("placeOrder"))
                .allMatch(e -> "CROSS_SERVICE".equals(e.getCallType())), "别的服务的调用者标 CROSS_SERVICE");
        assertFalse(r.getCallChainEdges().stream().filter(e -> e.getCallerName().contains("getUser"))
                .allMatch(e -> "CROSS_SERVICE".equals(e.getCallType())));
        verify(llm, never()).completeJson(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("关掉跨服务开关：只查项目内的入口与调用者")
    void crossServiceSwitchOff() {
        KgMcpClient kg = mock(KgMcpClient.class);
        AgentLlmClient llm = mock(AgentLlmClient.class);
        when(kg.entriesAffectingClass(eq(CLASS), anyList(), eq(false))).thenReturn(List.of());
        when(kg.callersOfClass(eq(CLASS), eq(USER), anyInt(), eq(false))).thenReturn(List.of());
        ImpactAnalysisService svc = new ImpactAnalysisService(kg, llm, mock(Neo4jApiClientNodeRepository.class), false);

        ImpactResult r = svc.analyze(USER, diffWith("src/main/java/com/demo/user/UserService.java"));

        assertTrue(r.getAffectedEntryPoints().isEmpty());
        assertEquals(0, r.getCrossServiceEntryCount());
        verify(kg, never()).entriesAffectingClass(anyString(), anyList(), eq(true));
        verify(kg, never()).callersOfClass(anyString(), anyString(), anyInt(), eq(true));
    }

    private static DiffResult diffWith(String filePath) {
        DiffResult.FileDiff file = new DiffResult.FileDiff();
        file.setFilePath(filePath);
        file.setChangeType("MODIFY");
        file.setAdditions(5);
        file.setDeletions(1);
        DiffResult d = new DiffResult();
        d.setSourceBranch("feature/x");
        d.setTargetBranch("master");
        d.setTotalFiles(1);
        d.setTotalAdditions(5);
        d.setTotalDeletions(1);
        d.setFiles(new ArrayList<>(List.of(file)));
        return d;
    }

    private static Entry entry(String nodeId, String cls, String method, String type, String project, String service,
                               String key, String verb, String path) {
        return new Entry(nodeId, cls, method, type, project, service, key, verb, path);
    }
}
