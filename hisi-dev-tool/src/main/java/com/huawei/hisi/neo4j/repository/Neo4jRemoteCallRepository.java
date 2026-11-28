package com.huawei.hisi.neo4j.repository;

import org.springframework.data.neo4j.repository.Neo4jRepository;
import org.springframework.data.neo4j.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 跨服务弱依赖边 {@code (:Method)-[:CALLS_REMOTE]->(:Method)}。
 *
 * <p>用独立关系类型而不是 {@code CALLS}：现有 {@code [:CALLS*]} 遍历不按 callType 过滤，
 * 弱依赖混进去会被当强调用穿过。调用链查询需要带出跨服务关系时显式同时跟两种关系。
 */
@Repository
public interface Neo4jRemoteCallRepository extends Neo4jRepository<com.huawei.hisi.neo4j.model.MethodNode, String> {

    /** 已匹配的边：目标方法存在（提供方已建图）。 */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MATCH (callee:Method {nodeId: rel.calleeId})
        MERGE (caller)-[r:CALLS_REMOTE]->(callee)
        SET r.protocol = rel.protocol,
            r.confidence = rel.confidence,
            r.evidence = rel.evidence,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint,
            r.callLine = rel.callLine,
            r.projectPath = caller.projectPath
        """)
    void createRemoteCalls(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 未解析的边：目标服务没建图或没对上任何入口。callee 用占位节点（language='external'），
     * 调用链不断在代理方法上，并且能看出「这里调了一个外部服务、但目标未知」。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MERGE (callee:Method {nodeId: rel.calleeId})
        ON CREATE SET callee.methodName = rel.methodName,
                      callee.className  = rel.className,
                      callee.language   = 'external',
                      callee.projectPath = rel.projectPath
        MERGE (caller)-[r:CALLS_REMOTE]->(callee)
        SET r.protocol = rel.protocol,
            r.confidence = 'UNRESOLVED',
            r.evidence = rel.evidence,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint,
            r.callLine = rel.callLine,
            r.projectPath = caller.projectPath
        """)
    void createUnresolvedRemoteCalls(@Param("relations") List<Map<String, Object>> relations);

    /** 删掉这些项目作为调用方的全部跨服务边（先算、再删、后写里的「删」）。 */
    @Query("""
        MATCH (a:Method)-[r:CALLS_REMOTE]->()
        WHERE a.projectPath IN $projectPaths
        DELETE r
        RETURN count(r) AS deleted
        """)
    long deleteByCallerProjects(@Param("projectPaths") List<String> projectPaths);

    /** 全局重新匹配时：删掉全部跨服务边与它们建出来的占位节点。 */
    @Query("""
        MATCH (a:Method)-[r:CALLS_REMOTE]->(b)
        DELETE r
        WITH DISTINCT b
        WHERE b.language = 'external' AND NOT (b)<--()
        DETACH DELETE b
        """)
    void deleteAll();

    /** 统计：按协议 × 置信度。 */
    @Query("""
        MATCH ()-[r:CALLS_REMOTE]->()
        RETURN r.protocol AS protocol, r.confidence AS confidence, count(*) AS count
        """)
    List<Map<String, Object>> stats();

    /** 某方法的跨服务出边（带目标方法信息），供调用链下游带出。 */
    @Query("""
        MATCH (a:Method {nodeId: $nodeId})-[r:CALLS_REMOTE]->(b:Method)
        RETURN b.nodeId AS nodeId, b.className AS className, b.methodName AS methodName,
               b.signature AS signature, b.filePath AS filePath, b.startLine AS startLine,
               b.description AS description, b.projectPath AS projectPath, b.language AS language,
               r.protocol AS callType, r.callLine AS callLine, r.confidence AS confidence,
               r.evidence AS evidence, r.targetService AS targetService, 'REMOTE' AS bridgeType
        """)
    List<Map<String, Object>> findRemoteCallees(@Param("nodeId") String nodeId);

    /** 某方法的跨服务入边（上游消费方），供影响面/上游遍历带出。 */
    @Query("""
        MATCH (a:Method)-[r:CALLS_REMOTE]->(b:Method {nodeId: $nodeId})
        RETURN a.nodeId AS nodeId, a.className AS className, a.methodName AS methodName,
               a.signature AS signature, a.filePath AS filePath, a.startLine AS startLine,
               a.description AS description, a.projectPath AS projectPath, a.language AS language,
               r.protocol AS callType, r.callLine AS callLine, r.confidence AS confidence,
               r.evidence AS evidence, r.targetService AS targetService, 'REMOTE' AS bridgeType
        """)
    List<Map<String, Object>> findRemoteCallers(@Param("nodeId") String nodeId);

    // ── 匹配输入的读取 ──

    /** 提供方入口里参与匹配的那部分：HTTP（有动词和路径）与登记了契约的 RPC 入口、MQ 消费者。 */
    @Query("""
        MATCH (e:EntryPoint)
        WHERE (e.entryType = 'HTTP' AND e.path IS NOT NULL)
           OR (e.rpcSignature IS NOT NULL)
           OR (e.entryType = 'MQ_CONSUMER')
        RETURN e.projectPath AS projectPath, e.microService AS serviceName, e.entryType AS entryType,
               e.entryId AS entryId, e.methodNodeId AS methodNodeId, e.httpMethod AS httpMethod,
               e.path AS path, e.rpcSignature AS rpcSignature, e.rpcVersion AS rpcVersion,
               e.rpcGroup AS rpcGroup, e.topic AS topic, e.entryKey AS entryKey
        """)
    List<Map<String, Object>> findMatchableEndpoints();

    /** projectPath → 服务名（:Service 身份）。 */
    @Query("MATCH (s:Service) WHERE s.serviceName IS NOT NULL RETURN s.projectPath AS projectPath, s.serviceName AS serviceName")
    List<Map<String, Object>> findServiceNames();
}
