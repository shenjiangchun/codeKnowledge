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

    /**
     * 已匹配的边：目标方法存在（提供方已建图）。返回实际写入条数——调用方或目标方法节点对不上的行会被 MATCH 滤掉，
     * 调用方要拿这个数对账，不能默认「匹配上 = 写进去了」。
     *
     * <p>边的身份 = (调用方, 目标, 调用行, 协议)：同一个方法里既走 Feign 又走 RestTemplate 调到同一个远端方法时是两条边，
     * 不带属性的 MERGE 会让后写的覆盖先写的（真机上 Feign EXACT 边被 HTTP INFERRED 边盖掉过）。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MATCH (callee:Method {nodeId: rel.calleeId})
        MERGE (caller)-[r:CALLS_REMOTE {callLine: rel.callLine, protocol: rel.protocol}]->(callee)
        SET r.confidence = rel.confidence,
            r.evidence = rel.evidence,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint,
            r.projectPath = caller.projectPath
        RETURN count(r) AS written
        """)
    long createRemoteCalls(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 未解析的边：目标服务没建图或没对上任何入口。callee 用占位节点（language='external'），
     * 调用链不断在代理方法上，并且能看出「这里调了一个外部服务、但目标未知」。返回实际写入条数。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MERGE (callee:Method {nodeId: rel.calleeId})
        ON CREATE SET callee.methodName = rel.methodName,
                      callee.className  = rel.className,
                      callee.language   = 'external',
                      callee.projectPath = rel.projectPath
        MERGE (caller)-[r:CALLS_REMOTE {callLine: rel.callLine, protocol: rel.protocol}]->(callee)
        SET r.confidence = 'UNRESOLVED',
            r.evidence = rel.evidence,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint,
            r.projectPath = caller.projectPath
        RETURN count(r) AS written
        """)
    long createUnresolvedRemoteCalls(@Param("relations") List<Map<String, Object>> relations);

    /** 这些 nodeId 里真实存在的 Method 节点（落边前对账用：提供方方法节点不在的匹配不能当成写成功了）。 */
    @Query("""
        MATCH (m:Method) WHERE m.nodeId IN $nodeIds RETURN m.nodeId AS nodeId
        """)
    List<String> existingMethodNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 删掉这些项目作为调用方的全部跨服务边（先算、再删、后写里的「删」）。
     * 先收集再删：删完之后再 count 在部分版本上拿不到行，聚合写法恒返回一行。
     */
    @Query("""
        MATCH (a:Method)-[r:CALLS_REMOTE]->(b)
        WHERE a.projectPath IN $projectPaths
        WITH collect(r) AS rels
        FOREACH (rel IN rels | DELETE rel)
        RETURN size(rels) AS deleted
        """)
    long deleteByCallerProjects(@Param("projectPaths") List<String> projectPaths);

    /**
     * 清掉没有任何关系的跨服务占位节点（目标服务后来建了图，或调用方 rebuilt 后 outbound 没了）。
     * 只认本模块建的占位（nodeId 以 external: 开头），不碰 Python 建图的 http-bridge:/mq-bridge: 占位节点。
     * 必须在删边的语句之后单独执行：同一条语句里删了边再判断「没有入边」不可靠。
     */
    @Query("""
        MATCH (b:Method)
        WHERE b.language = 'external' AND b.nodeId STARTS WITH 'external:' AND NOT (b)--()
        DELETE b
        RETURN count(b) AS removed
        """)
    long deleteOrphanPlaceholders();

    /** 全局重新匹配时：删掉全部跨服务边（占位节点由 {@link #deleteOrphanPlaceholders} 在这之后单独清）。 */
    @Query("""
        MATCH (a:Method)-[r:CALLS_REMOTE]->(b)
        WITH collect(r) AS rels
        FOREACH (rel IN rels | DELETE rel)
        """)
    void deleteAll();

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
}
