package com.huawei.hisi.neo4j.repository;

import org.springframework.data.neo4j.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.neo4j.repository.Neo4jRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 出站调用节点的落库与查询。节点由 {@code OutboundCallNode} 的属性 Map MERGE，
 * 与调用方方法的关系 {@code HAS_OUTBOUND} 一并建立（方法节点已存在才连得上）。
 */
@Repository
public interface Neo4jOutboundCallRepository extends Neo4jRepository<com.huawei.hisi.neo4j.model.OutboundCallNode, String> {

    @Query("""
        UNWIND $nodes AS n
        MERGE (o:OutboundCall {outboundId: n.outboundId})
        SET o.projectPath = n.projectPath,
            o.callerMethodNodeId = n.callerMethodNodeId,
            o.callerClassName = n.callerClassName,
            o.callerMethodName = n.callerMethodName,
            o.protocol = n.protocol,
            o.targetInterface = n.targetInterface,
            o.targetMethod = n.targetMethod,
            o.paramTypes = n.paramTypes,
            o.version = n.version,
            o.group = n.group,
            o.targetServiceName = n.targetServiceName,
            o.httpMethod = n.httpMethod,
            o.path = n.path,
            o.topic = n.topic,
            o.callLine = n.callLine,
            o.evidence = n.evidence
        WITH o
        MATCH (m:Method {nodeId: o.callerMethodNodeId})
        MERGE (m)-[:HAS_OUTBOUND]->(o)
        """)
    void mergeAll(@Param("nodes") List<Map<String, Object>> nodes);

    /** 按项目删掉出站调用节点（全量重建该项目前；DETACH 连带删掉指向它的 CALLS_REMOTE）。 */
    @Query("MATCH (o:OutboundCall) WHERE o.projectPath = $projectPath DETACH DELETE o")
    void deleteByProjectPath(@Param("projectPath") String projectPath);

    /** 按文件对应的调用方方法删（增量重建某几个文件时，先清掉这些方法的旧出站调用）。 */
    @Query("""
        UNWIND $methodNodeIds AS id
        MATCH (m:Method {nodeId: id})-[r:HAS_OUTBOUND]->(o:OutboundCall)
        DETACH DELETE o
        """)
    void deleteByCallerMethodIds(@Param("methodNodeIds") List<String> methodNodeIds);

    /** 全部出站调用（投影；全局重算用）。 */
    @Query("""
        MATCH (o:OutboundCall)
        RETURN o.outboundId AS outboundId, o.projectPath AS projectPath,
               o.callerMethodNodeId AS callerMethodNodeId, o.callerClassName AS callerClassName,
               o.callerMethodName AS callerMethodName, o.protocol AS protocol,
               o.targetInterface AS targetInterface, o.targetMethod AS targetMethod,
               o.paramTypes AS paramTypes, o.version AS version, o.group AS group,
               o.targetServiceName AS targetServiceName, o.httpMethod AS httpMethod,
               o.path AS path, o.topic AS topic, o.callLine AS callLine, o.evidence AS evidence
        """)
    List<Map<String, Object>> findAllProjected();

    /** 某项目全部出站调用（投影）。 */
    @Query("""
        MATCH (o:OutboundCall) WHERE o.projectPath IN $projectPaths
        RETURN o.outboundId AS outboundId, o.projectPath AS projectPath,
               o.callerMethodNodeId AS callerMethodNodeId, o.callerClassName AS callerClassName,
               o.callerMethodName AS callerMethodName, o.protocol AS protocol,
               o.targetInterface AS targetInterface, o.targetMethod AS targetMethod,
               o.paramTypes AS paramTypes, o.version AS version, o.group AS group,
               o.targetServiceName AS targetServiceName, o.httpMethod AS httpMethod,
               o.path AS path, o.topic AS topic, o.callLine AS callLine, o.evidence AS evidence
        """)
    List<Map<String, Object>> findByProjectPaths(@Param("projectPaths") List<String> projectPaths);
}
