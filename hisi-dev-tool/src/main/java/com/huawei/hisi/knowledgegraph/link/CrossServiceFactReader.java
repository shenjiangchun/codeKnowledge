package com.huawei.hisi.knowledgegraph.link;

import lombok.RequiredArgsConstructor;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 跨服务匹配的输入读取。用 {@link Neo4jClient} 显式执行而不是仓储注解：
 * Spring Data Neo4j 把返回 {@code Map} 的查询方法按「单值映射」处理，多列记录会抛
 * {@code Records with more than one value cannot be converted without a mapper}（真机上踩到）。
 */
@Component
@RequiredArgsConstructor
public class CrossServiceFactReader {

    private static final String OUTBOUND_COLS = """
            RETURN o.outboundId AS outboundId, o.projectPath AS projectPath,
                   o.callerMethodNodeId AS callerMethodNodeId, o.callerClassName AS callerClassName,
                   o.callerMethodName AS callerMethodName, o.protocol AS protocol,
                   o.targetInterface AS targetInterface, o.targetMethod AS targetMethod,
                   o.paramTypes AS paramTypes, o.version AS version, o.group AS group,
                   o.targetServiceName AS targetServiceName, o.httpMethod AS httpMethod,
                   o.path AS path, o.topic AS topic, o.callLine AS callLine, o.evidence AS evidence
            """;

    private final Neo4jClient neo4jClient;

    /** 全部出站调用；{@code projectPaths} 非空时只取这些项目的。 */
    public List<Map<String, Object>> outboundCalls(List<String> projectPaths) {
        // projectPaths 为空 → 全部
        String cypher = "MATCH (o:OutboundCall) WHERE $projectPaths = [] OR o.projectPath IN $projectPaths " + OUTBOUND_COLS;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /** 提供方入口里参与匹配的那部分：HTTP（有动词和路径）、登记了契约的 RPC 入口、MQ 消费者。 */
    public List<Map<String, Object>> matchableEndpoints() {
        return matchableEndpoints(List.of());
    }

    /**
     * 同上，但限定提供方项目范围：{@code projectPaths} 非空时只取这些项目的入口
     * （聚合项目范围：匹配只发生在范围内，范围外调用落 UNRESOLVED 占位边）。
     */
    public List<Map<String, Object>> matchableEndpoints(List<String> projectPaths) {
        String cypher = """
                MATCH (e:EntryPoint)
                WHERE ($projectPaths = [] OR e.projectPath IN $projectPaths)
                  AND ((e.entryType = 'HTTP' AND e.path IS NOT NULL)
                   OR (e.rpcSignature IS NOT NULL)
                   OR (e.entryType = 'MQ_CONSUMER'))
                RETURN e.projectPath AS projectPath, e.microService AS serviceName, e.entryType AS entryType,
                       e.entryId AS entryId, e.methodNodeId AS methodNodeId, e.httpMethod AS httpMethod,
                       e.path AS path, e.rpcSignature AS rpcSignature, e.rpcVersion AS rpcVersion,
                       e.rpcGroup AS rpcGroup, e.topic AS topic, e.entryKey AS entryKey,
                       e.interfaceDeclared AS interfaceDeclared
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /** projectPath → 服务名（:Service 身份）。 */
    public List<Map<String, Object>> serviceNames() {
        return serviceNames(List.of());
    }

    /** 同上，但限定项目范围。 */
    public List<Map<String, Object>> serviceNames(List<String> projectPaths) {
        return toList(neo4jClient.query(
                "MATCH (s:Service) WHERE s.serviceName IS NOT NULL "
                + "AND ($projectPaths = [] OR s.projectPath IN $projectPaths) "
                + "RETURN s.projectPath AS projectPath, s.serviceName AS serviceName")
                .bind(projectPaths).to("projectPaths").fetch().all());
    }

    /** 边统计：协议 × 置信度。 */
    public List<Map<String, Object>> remoteCallStats() {
        return toList(neo4jClient.query(
                "MATCH ()-[r:CALLS_REMOTE]->() RETURN r.protocol AS protocol, r.confidence AS confidence, count(*) AS count")
                .fetch().all());
    }

    // ── 调用链遍历读接口（GraphNode / GraphEdge 要带的字段都在这里取） ──

    private static final String REMOTE_NODE_COLS = """
            , b.className AS className, b.methodName AS methodName, b.signature AS signature,
              b.filePath AS filePath, b.startLine AS startLine, b.description AS description,
              b.projectPath AS projectPath, b.language AS language
            """;
    private static final String REMOTE_EDGE_COLS = """
            , r.protocol AS protocol, r.callLine AS callLine, r.confidence AS confidence,
              r.evidence AS evidence, r.targetService AS targetService, r.targetEndpoint AS targetEndpoint
            """;

    /** 某方法的跨服务出边：另一端节点 + 边属性（protocol / confidence / evidence / targetService / callLine）。 */
    public List<Map<String, Object>> remoteCallees(String nodeId) {
        String cypher = "MATCH (a:Method {nodeId: $nodeId})-[r:CALLS_REMOTE]->(b:Method)"
                + " RETURN b.nodeId AS otherId" + REMOTE_NODE_COLS + REMOTE_EDGE_COLS;
        return toList(neo4jClient.query(cypher).bind(nodeId).to("nodeId").fetch().all());
    }

    /** 某方法的跨服务入边：调用方节点 + 边属性。 */
    public List<Map<String, Object>> remoteCallers(String nodeId) {
        String cypher = "MATCH (a:Method)-[r:CALLS_REMOTE]->(b:Method {nodeId: $nodeId})"
                + " RETURN a.nodeId AS otherId" + REMOTE_NODE_COLS.replace("b.", "a.") + REMOTE_EDGE_COLS;
        return toList(neo4jClient.query(cypher).bind(nodeId).to("nodeId").fetch().all());
    }

    /**
     * 沿跨服务边能到达的上游方法（谁隔着服务调用到它，1..maxDepth 跳），去重后只返回节点本身。
     * 变长路径的跳数不能绑定参数，这里对整数做格式化拼接。
     */
    public List<Map<String, Object>> remoteAncestors(String nodeId, int maxDepth) {
        String cypher = """
                MATCH (a:Method)-[:CALLS_REMOTE*1..%d]->(b:Method {nodeId: $nodeId})
                RETURN DISTINCT a.nodeId AS nodeId, a.className AS className, a.methodName AS methodName,
                       a.signature AS signature, a.projectPath AS projectPath
                """.formatted(Math.max(1, Math.min(maxDepth, 10)));
        return toList(neo4jClient.query(cypher).bind(nodeId).to("nodeId").fetch().all());
    }

    /** 沿跨服务边能到达的下游方法（它隔着服务调到了谁，1..maxDepth 跳）。 */
    public List<Map<String, Object>> remoteDescendants(String nodeId, int maxDepth) {
        String cypher = """
                MATCH (a:Method {nodeId: $nodeId})-[:CALLS_REMOTE*1..%d]->(b:Method)
                RETURN DISTINCT b.nodeId AS nodeId, b.className AS className, b.methodName AS methodName,
                       b.signature AS signature, b.projectPath AS projectPath, b.language AS language
                """.formatted(Math.max(1, Math.min(maxDepth, 10)));
        return toList(neo4jClient.query(cypher).bind(nodeId).to("nodeId").fetch().all());
    }

    /**
     * 一个项目的跨服务依赖图：项目内方法经 CALLS_REMOTE 连到的外部服务，以及连进来的外部服务。
     * 供服务拓扑 / 影响分析确定「要一起看哪些服务」。
     */
    public List<Map<String, Object>> remoteNeighbors(String projectPath) {
        String cypher = """
                MATCH (a:Method {projectPath: $project})-[r:CALLS_REMOTE]->(b:Method)
                WHERE b.projectPath <> $project
                RETURN 'OUT' AS direction, b.projectPath AS otherProject, r.confidence AS confidence, count(*) AS count
                UNION
                MATCH (a:Method)-[r:CALLS_REMOTE]->(b:Method {projectPath: $project})
                WHERE a.projectPath <> $project
                RETURN 'IN' AS direction, a.projectPath AS otherProject, r.confidence AS confidence, count(*) AS count
                """;
        return toList(neo4jClient.query(cypher).bind(projectPath).to("project").fetch().all());
    }

    /** 跨服务边明细（带两端方法信息）：这些项目作为调用方或被调方的边；projectPaths 为空 = 全部。 */
    public List<Map<String, Object>> remoteEdgeList(List<String> projectPaths) {
        String cypher = """
                MATCH (a:Method)-[r:CALLS_REMOTE]->(b:Method)
                WHERE $projectPaths = [] OR a.projectPath IN $projectPaths OR b.projectPath IN $projectPaths
                RETURN a.nodeId AS callerId, a.className AS callerClassName, a.methodName AS callerMethodName,
                       a.projectPath AS callerProject, a.filePath AS callerFilePath, a.startLine AS callerStartLine,
                       b.nodeId AS calleeId, b.className AS calleeClassName, b.methodName AS calleeMethodName,
                       b.projectPath AS calleeProject, b.filePath AS calleeFilePath, b.startLine AS calleeStartLine,
                       b.language AS calleeLanguage,
                       r.protocol AS protocol, r.confidence AS confidence, r.targetService AS targetService,
                       r.targetEndpoint AS targetEndpoint, r.callLine AS callLine, r.evidence AS evidence
                ORDER BY callerProject, callerClassName, callLine
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /**
     * 与这些项目相关的跨服务边（它们发出的 + 指向它们的），按 调用方项目 × 目标项目 × 协议 × 置信度 聚合。
     * 服务拓扑用。{@code projectPaths} 为空 = 全部。
     */
    public List<Map<String, Object>> remoteEdgesAggregated(List<String> projectPaths) {
        String cypher = """
                MATCH (a:Method)-[r:CALLS_REMOTE]->(b:Method)
                WHERE $projectPaths = [] OR a.projectPath IN $projectPaths OR b.projectPath IN $projectPaths
                RETURN a.projectPath AS callerProject, b.projectPath AS calleeProject, b.language AS calleeLanguage,
                       r.protocol AS protocol, r.confidence AS confidence, r.targetService AS targetService,
                       count(*) AS count
                """;
        return toList(neo4jClient.query(cypher).bind(projectPaths).to("projectPaths").fetch().all());
    }

    /**
     * 指向某提供方的调用方项目（提供方建完图后，这些调用方对它的匹配可能变了，要跟着局部重算）：
     * 出站调用写的目标服务名 = 提供方服务名（Feign name / URL 主机名），或目标接口 = 提供方登记过的契约接口
     * （Dubbo / gRPC / 共享 API 的 Feign 走注册中心，调用方不写服务名，只能按接口全限定名找）。
     */
    public List<String> callerProjectsTargeting(String providerProject) {
        String cypher = """
                OPTIONAL MATCH (s:Service {projectPath: $project})
                OPTIONAL MATCH (e:EntryPoint) WHERE e.projectPath = $project AND e.interfaceName IS NOT NULL
                WITH collect(DISTINCT s.serviceName) AS names, collect(DISTINCT e.interfaceName) AS interfaces
                MATCH (o:OutboundCall)
                WHERE o.projectPath <> $project
                  AND (o.targetServiceName IN names OR o.targetInterface IN interfaces)
                RETURN DISTINCT o.projectPath AS projectPath
                """;
        return neo4jClient.query(cypher).bind(providerProject).to("project").fetch().all()
                .stream().map(r -> String.valueOf(r.get("projectPath"))).toList();
    }

    private static List<Map<String, Object>> toList(Collection<Map<String, Object>> rows) {
        return rows.stream().map(CrossServiceFactReader::nullable).toList();
    }

    /** Neo4jClient 返回的不可变 Map 可能不带 null 键；统一成可变的 HashMap，方便下游按 get 判空。 */
    private static Map<String, Object> nullable(Map<String, Object> row) {
        return new java.util.HashMap<>(row);
    }
}
