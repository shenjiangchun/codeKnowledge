package com.huawei.hisi.knowledgegraph.link;

import lombok.RequiredArgsConstructor;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 前端 → 后端匹配的输入读取（Neo4jClient 显式执行；返回 Map 的查询不能走仓储注解）。
 * 读 ApiClient 调用事实与后端 HTTP 入口事实，以及经 CALLS_BACKEND 连接的关联项目（搜索范围展开用）。
 */
@Component
@RequiredArgsConstructor
public class FrontendBackendFactReader {

    private final Neo4jClient neo4jClient;

    /** ApiClient 调用事实；projectPaths 为空 = 全部。 */
    public List<Map<String, Object>> apiClients(List<String> projectPaths) {
        String cypher = """
                MATCH (a:ApiClient)
                WHERE $projectPaths = [] OR a.projectPath IN $projectPaths
                RETURN a.apiClientId AS id, a.method AS method, a.url AS url,
                       a.projectPath AS projectPath, a.sourceFile AS sourceFile
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /** 全部后端 HTTP 入口（接口上的映射声明不是端点，排除）。 */
    public List<Map<String, Object>> httpEntryPoints() {
        return httpEntryPoints(List.of());
    }

    /**
     * 同上，但限定提供方项目范围：{@code projectPaths} 非空时只取这些项目的后端入口
     * （聚合项目范围：前端调用只与范围内的后端匹配，范围外落 UNRESOLVED 占位边）。
     */
    public List<Map<String, Object>> httpEntryPoints(List<String> projectPaths) {
        String cypher = """
                MATCH (e:EntryPoint)
                WHERE ($projectPaths = [] OR e.projectPath IN $projectPaths)
                  AND (e.entryType = 'HTTP' OR e.entryType = 'FASTAPI_ROUTE')
                  AND e.path IS NOT NULL AND e.path <> ''
                  AND (e.interfaceDeclared IS NULL OR e.interfaceDeclared = false)
                RETURN e.entryId AS entryId, e.httpMethod AS httpMethod, e.path AS path,
                       e.projectPath AS projectPath, e.microService AS serviceName
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /** 经 CALLS_BACKEND 与给定项目相连的其它项目（两侧都算，占位入口排除），搜索范围展开用。 */
    public List<String> connectedProjectPaths(List<String> projectPaths) {
        if (projectPaths == null || projectPaths.isEmpty()) return List.of();
        String cypher = """
                MATCH (a:ApiClient)-[:CALLS_BACKEND]->(e:EntryPoint)
                WHERE (a.projectPath IN $paths OR e.projectPath IN $paths)
                  AND NOT (e.language = 'external')
                RETURN DISTINCT a.projectPath AS p
                UNION
                MATCH (a:ApiClient)-[:CALLS_BACKEND]->(e:EntryPoint)
                WHERE (a.projectPath IN $paths OR e.projectPath IN $paths)
                  AND NOT (e.language = 'external')
                RETURN DISTINCT e.projectPath AS p
                """;
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : toList(neo4jClient.query(cypher).bind(projectPaths).to("paths").fetch().all())) {
            Object p = row.get("p");
            if (p != null && !out.contains(String.valueOf(p))) out.add(String.valueOf(p));
        }
        return out;
    }

    /** 全部前端项目路径（有 ApiClient 节点的）。 */
    public List<String> frontendProjectPaths() {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : toList(neo4jClient.query(
                "MATCH (a:ApiClient) WHERE a.projectPath IS NOT NULL RETURN DISTINCT a.projectPath AS p").fetch().all())) {
            Object p = row.get("p");
            if (p != null) out.add(String.valueOf(p));
        }
        return out;
    }

    /** 边统计：置信度分布。 */
    public List<Map<String, Object>> callBackendStats() {
        return toList(neo4jClient.query(
                "MATCH ()-[r:CALLS_BACKEND]->() RETURN r.confidence AS confidence, count(*) AS count").fetch().all());
    }

    /** 边明细（带两端信息与置信度、证据）；projectPaths 为空 = 全部。 */
    public List<Map<String, Object>> callBackendEdges(List<String> projectPaths) {
        String cypher = """
                MATCH (a:ApiClient)-[r:CALLS_BACKEND]->(e:EntryPoint)
                WHERE $projectPaths = [] OR a.projectPath IN $projectPaths OR e.projectPath IN $projectPaths
                RETURN a.apiClientId AS clientId, a.method AS clientMethod, a.url AS clientUrl,
                       a.sourceFile AS sourceFile, a.componentName AS componentName, a.projectPath AS frontendProject,
                       e.entryId AS entryId, e.entryKey AS entryKey, e.entryType AS entryType,
                       e.projectPath AS backendProject, e.language AS backendLanguage,
                       r.method AS method, r.confidence AS confidence, left(r.evidence, 120) AS evidence
                ORDER BY frontendProject, sourceFile, entryId
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    private static List<Map<String, Object>> toList(Collection<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            out.add(new HashMap<>(row));
        }
        return out;
    }
}
