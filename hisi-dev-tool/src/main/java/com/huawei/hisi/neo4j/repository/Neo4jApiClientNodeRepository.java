package com.huawei.hisi.neo4j.repository;

import com.huawei.hisi.neo4j.model.ApiClientNode;
import org.springframework.data.neo4j.repository.Neo4jRepository;
import org.springframework.data.neo4j.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * ApiClientNode Repository (Neo4j)
 * 前端 API 调用点节点的 CRUD 与批量 MERGE 保存。
 */
@Repository
public interface Neo4jApiClientNodeRepository extends Neo4jRepository<ApiClientNode, String> {

    List<ApiClientNode> findByProjectPath(String projectPath);

    /**
     * 按多项目路径批量查询 API 调用点节点（IN 子句，跨层骨架图用）。
     */
    @Query("""
        MATCH (a:ApiClient)
        WHERE a.projectPath IN $projectPaths
        RETURN a
        """)
    List<ApiClientNode> findByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 批量查询 ApiClient -[:CALLS_BACKEND]-> EntryPoint 跨层边（跨层骨架图用，带置信度）。
     */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->(e:EntryPoint)
        WHERE a.projectPath IN $projectPaths
        RETURN a.apiClientId AS apiClientId, e.entryId AS entryId, r.method AS method, r.confidence AS confidence
        """)
    List<CallsBackendEdge> findCallsBackendEdgesByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    record CallsBackendEdge(String apiClientId, String entryId, String method, String confidence) {}

    /**
     * 批量 MERGE 保存 API 调用点节点（幂等）。
     */
    @Query("""
        UNWIND $nodes AS n
        MERGE (a:ApiClient {apiClientId: n.apiClientId})
        SET a.method = n.method,
            a.url = n.url,
            a.sourceFile = n.sourceFile,
            a.componentName = n.componentName,
            a.projectPath = n.projectPath,
            a.language = n.language
        """)
    void mergeAll(@Param("nodes") List<Map<String, Object>> nodes);

    /**
     * 按项目路径删除所有 ApiClientNode。
     */
    @Query("MATCH (a:ApiClient {projectPath: $projectPath}) DETACH DELETE a")
    void detachDeleteByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 查某后端 EntryPoint 的前端调用方（沿 CALLS_BACKEND 边反向，带置信度）。
     */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->(e:EntryPoint {entryId: $entryId})
        WHERE e.language IS NULL OR e.language <> 'external'
        RETURN a.url AS url, a.sourceFile AS sourceFile, a.componentName AS componentName,
               a.projectPath AS projectPath, r.method AS method, r.confidence AS confidence
        """)
    List<ApiConsumerRow> findApiConsumersByEntryId(@Param("entryId") String entryId);

    record ApiConsumerRow(String url, String sourceFile, String componentName,
                          String projectPath, String method, String confidence) {}

    /**
     * 查某前端 ApiClient 调用的后端接口（沿 CALLS_BACKEND 边正向，带置信度）。
     */
    @Query("""
        MATCH (a:ApiClient {apiClientId: $apiClientId})-[r:CALLS_BACKEND]->(e:EntryPoint)
        RETURN e.entryId AS entryId, e.entryKey AS entryKey, e.entryType AS entryType,
               e.projectPath AS projectPath, r.method AS method, r.confidence AS confidence
        """)
    List<BackendDepRow> findBackendDepsByApiClientId(@Param("apiClientId") String apiClientId);

    record BackendDepRow(String entryId, String entryKey, String entryType,
                         String projectPath, String method, String confidence) {}

    // ==================== CALLS_BACKEND 弱依赖边（匹配式跨层关系） ====================

    /**
     * 已匹配的边。边的身份 = ApiClient × EntryPoint × 动词；两条边落到同一对节点时按置信度高的保留。
     * 返回实际写入条数（源/目标节点不在的会被 MATCH 滤掉，调用方对账用）。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (a:ApiClient {apiClientId: rel.apiClientId})
        MATCH (e:EntryPoint {entryId: rel.entryId})
        MERGE (a)-[r:CALLS_BACKEND {method: rel.method}]->(e)
        SET r.confidence = rel.confidence,
            r.evidence = rel.evidence
        RETURN count(r) AS written
        """)
    long createCallsBackendRelations(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 没对上的调用：目标用占位 EntryPoint（language='external'），边标 UNRESOLVED，链路可见「这里调了一个对不上的接口」。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (a:ApiClient {apiClientId: rel.apiClientId})
        MERGE (e:EntryPoint {entryId: rel.entryId})
        ON CREATE SET e.entryType = 'EXTERNAL_URL',
                      e.entryKey = rel.targetEndpoint,
                      e.language = 'external',
                      e.projectPath = 'external'
        MERGE (a)-[r:CALLS_BACKEND {method: rel.method}]->(e)
        SET r.confidence = 'UNRESOLVED',
            r.evidence = rel.evidence
        RETURN count(r) AS written
        """)
    long createUnresolvedCallsBackend(@Param("relations") List<Map<String, Object>> relations);

    /** 这些 apiClientId 里真实存在的（落边前对账）。 */
    @Query("MATCH (a:ApiClient) WHERE a.apiClientId IN $ids RETURN a.apiClientId AS apiClientId")
    List<String> existingApiClientIds(@Param("ids") List<String> ids);

    /** 删掉这些前端项目的全部跨层边，返回条数。 */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->()
        WHERE a.projectPath IN $projectPaths
        WITH collect(r) AS rels
        FOREACH (rel IN rels | DELETE rel)
        RETURN size(rels) AS deleted
        """)
    long deleteCallsBackendByFrontendProjects(@Param("projectPaths") List<String> projectPaths);

    /** 全局重算：删全部跨层边。 */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->()
        WITH collect(r) AS rels
        FOREACH (rel IN rels | DELETE rel)
        """)
    void deleteAllCallsBackend();

    /** 清掉没有入边的跨层占位入口（本模块建的 EXTERNAL_URL 占位）。 */
    @Query("""
        MATCH (e:EntryPoint)
        WHERE e.entryType = 'EXTERNAL_URL' AND NOT (e)<--()
        DELETE e
        RETURN count(e) AS removed
        """)
    long deleteOrphanExternalUrlEntries();

    /**
     * 读取某项目下尚无 descriptionEmbedding 的 ApiClient 节点（待向量化）。
     */
    @Query("""
        MATCH (a:ApiClient {projectPath: $projectPath})
        WHERE a.descriptionEmbedding IS NULL
        RETURN a
        """)
    List<ApiClientNode> findWithoutEmbeddingByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 写回 ApiClient 的 descriptionEmbedding 向量。
     */
    @Query("""
        MATCH (a:ApiClient {apiClientId: $apiClientId})
        SET a.descriptionEmbedding = $embedding
        """)
    void updateDescriptionEmbedding(@Param("apiClientId") String apiClientId,
                                    @Param("embedding") List<Double> embedding);

    // ==================== CALLS_BACKEND 查询带出（爆炸半径 / 调用链 / 合入影响） ====================

    /** 一批后端入口的前端调用方（CALLS_BACKEND 反向）：爆炸半径 / 合入影响分析带出受影响前端。 */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->(e:EntryPoint)
        WHERE e.entryId IN $entryIds AND (e.language IS NULL OR e.language <> 'external')
        RETURN e.entryId AS entryId, a.apiClientId AS apiClientId, a.url AS url,
               a.sourceFile AS sourceFile, a.componentName AS componentName,
               a.projectPath AS projectPath, r.confidence AS confidence
        """)
    List<FrontendCallerRow> findFrontendCallersByEntryIds(@Param("entryIds") List<String> entryIds);

    record FrontendCallerRow(String entryId, String apiClientId, String url, String sourceFile,
                             String componentName, String projectPath, String confidence) {}

    /** 直接调这个方法入口（EntryPoint.methodNodeId）的前端调用点：调用链上游跨层带出。 */
    @Query("""
        MATCH (a:ApiClient)-[r:CALLS_BACKEND]->(e:EntryPoint)
        WHERE e.methodNodeId = $methodNodeId AND (e.language IS NULL OR e.language <> 'external')
        RETURN a.apiClientId AS id, a.url AS url, a.sourceFile AS sourceFile,
               a.componentName AS componentName, a.projectPath AS projectPath,
               r.confidence AS confidence
        """)
    List<ApiClientCallerRow> findApiClientsCallingEntryMethod(@Param("methodNodeId") String methodNodeId);

    record ApiClientCallerRow(String id, String url, String sourceFile,
                              String componentName, String projectPath, String confidence) {}

    /** 这个前端调用点命中的后端入口（CALLS_BACKEND 正向，含占位）：调用链下游跨层带出。 */
    @Query("""
        MATCH (a:ApiClient {apiClientId: $apiClientId})-[r:CALLS_BACKEND]->(e:EntryPoint)
        RETURN e.entryId AS entryId, e.methodNodeId AS methodNodeId, e.entryKey AS entryKey,
               e.entryType AS entryType, r.confidence AS confidence
        """)
    List<BackendEntryRow> findBackendEntriesCalledByClient(@Param("apiClientId") String apiClientId);

    record BackendEntryRow(String entryId, String methodNodeId, String entryKey,
                           String entryType, String confidence) {}

    /** 这个组件直调的 ApiClient（INVOKES 正向）：调用链下游从组件出发带出。 */
    @Query("""
        MATCH (c:Component {componentId: $componentId})-[:INVOKES]->(a:ApiClient)
        RETURN a.apiClientId AS id, a.url AS url, a.sourceFile AS sourceFile,
               a.componentName AS componentName, a.projectPath AS projectPath
        """)
    List<ApiClientRow> findApiClientsInvokedByComponent(@Param("componentId") String componentId);

    record ApiClientRow(String id, String url, String sourceFile,
                        String componentName, String projectPath) {}

    /**
     * 语义检索：按描述向量索引命中 ApiClient 节点（带分数）。
     */    @Query("""
        CALL db.index.vector.queryNodes('apiClient_description_vector_index', $topK, $embedding)
        YIELD node AS a, score
        WHERE a.projectPath IN $projectPaths AND score >= $threshold
        RETURN a.apiClientId as apiClientId, a.method as method, a.url as url,
               a.sourceFile as sourceFile, a.componentName as componentName, a.projectPath as projectPath,
               score
        ORDER BY score DESC
        """)
    List<ApiClientWithScore> findByDescriptionVectorIndexWithScoreByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    record ApiClientWithScore(String apiClientId, String method, String url,
                              String sourceFile, String componentName, String projectPath,
                              Double score) {
        public ApiClientNode toApiClientNode() {
            return ApiClientNode.builder()
                .apiClientId(apiClientId)
                .method(method)
                .url(url)
                .sourceFile(sourceFile)
                .componentName(componentName)
                .projectPath(projectPath)
                .build();
        }
    }
}
