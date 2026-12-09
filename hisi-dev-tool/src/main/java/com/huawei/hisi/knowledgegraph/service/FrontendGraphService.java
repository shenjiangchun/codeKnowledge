package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.codegraph.FrontendAstParser;
import com.huawei.hisi.knowledgegraph.vector.FrontendNodeVectorizer;
import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.FrontendRouteNode;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import com.huawei.hisi.knowledgegraph.service.storage.KnowledgeGraphStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jakarta.annotation.PreDestroy;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 前端图构建：解析前端源码实体化 ApiClient / FrontendRoute / Component + Component-[:INVOKES]->ApiClient 边。
 *
 * <p>与「绑定」彻底解耦：前端项目与后端项目一样进 KG 建图队列，本服务只管前端自己的图；
 * 前端→后端的关系由 {@code FrontendBackendLinker} 在建图完成后自动匹配（局部重连 + 0 点全局），
 * 不强求先声明配对、也不限定后端数量。
 * 向量化异步执行（不阻塞建图与重连）：生成失败不影响建图结果。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FrontendGraphService {

    private final FrontendProjectDiscoverer frontendProjectDiscoverer;
    private final FrontendAstParser frontendAstParser;
    private final KnowledgeGraphStorageService storageService;
    private final Neo4jComponentNodeRepository componentNodeRepository;
    private final FrontendNodeVectorizer frontendNodeVectorizer;

    private final ExecutorService vectorizationExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fe-vectorizer");
        t.setDaemon(true);
        return t;
    });

    /**
     * 构建前端图（实体化 + 组件调用边）；向量化按需异步执行。
     *
     * @param frontendProjectPath 前端项目路径（需含 package.json）
     * @param generateVector      是否生成前端节点描述向量（异步，不阻塞返回）
     */
    public Map<String, Object> build(String frontendProjectPath, boolean generateVector) {
        frontendProjectDiscoverer.validateFrontendProject(frontendProjectPath);

        FrontendAstParser.ParseResult parseResult =
                frontendAstParser.parseDirectory(frontendProjectPath, frontendProjectPath);
        List<ApiClientNode> apiClients = parseResult.apiClients();
        List<FrontendRouteNode> routes = frontendAstParser.toFrontendRouteNodes(parseResult, frontendProjectPath);
        List<ComponentNode> components = parseResult.components();
        if (!components.isEmpty()) {
            storageService.saveComponentNodes(components);
        }
        if (!apiClients.isEmpty()) {
            storageService.saveApiClientNodes(apiClients);
        }
        if (!routes.isEmpty()) {
            storageService.saveFrontendRouteNodes(routes);
        }
        log.info("[FeGraph] 前端实体化完成: frontend={}, components={}, apiClients={}, routes={}",
                frontendProjectPath, components.size(), apiClients.size(), routes.size());

        // Component -[:INVOKES]-> ApiClient 边（仅组件内直调，componentName 非 null 的）
        List<Map<String, Object>> invokes = new ArrayList<>();
        for (ApiClientNode client : apiClients) {
            if (client.getComponentName() != null && !client.getComponentName().isBlank()) {
                Map<String, Object> rel = new LinkedHashMap<>();
                rel.put("componentId", ComponentNode.generateComponentId(frontendProjectPath, client.getComponentName()));
                rel.put("apiClientId", client.getApiClientId());
                invokes.add(rel);
            }
        }
        if (!invokes.isEmpty()) {
            componentNodeRepository.createInvokesRelations(invokes);
        }

        // 向量化异步：不阻塞建图与跨层重连（用户拍板 2）
        if (generateVector) {
            vectorizationExecutor.submit(() -> {
                try {
                    frontendNodeVectorizer.vectorize(frontendProjectPath);
                } catch (Exception e) {
                    log.warn("[FeGraph] 前端节点向量化失败（不影响建图）: {}", frontendProjectPath, e);
                }
            });
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("components", components.size());
        result.put("apiClients", apiClients.size());
        result.put("routes", routes.size());
        result.put("vectorization", generateVector ? "async" : "skipped");
        return result;
    }

    @PreDestroy
    void shutdown() {
        vectorizationExecutor.shutdownNow();
    }
}
