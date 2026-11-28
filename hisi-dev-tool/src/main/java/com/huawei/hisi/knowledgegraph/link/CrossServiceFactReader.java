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
        String cypher = """
                MATCH (e:EntryPoint)
                WHERE (e.entryType = 'HTTP' AND e.path IS NOT NULL)
                   OR (e.rpcSignature IS NOT NULL)
                   OR (e.entryType = 'MQ_CONSUMER')
                RETURN e.projectPath AS projectPath, e.microService AS serviceName, e.entryType AS entryType,
                       e.entryId AS entryId, e.methodNodeId AS methodNodeId, e.httpMethod AS httpMethod,
                       e.path AS path, e.rpcSignature AS rpcSignature, e.rpcVersion AS rpcVersion,
                       e.rpcGroup AS rpcGroup, e.topic AS topic, e.entryKey AS entryKey
                """;
        return toList(neo4jClient.query(cypher).fetch().all());
    }

    /** projectPath → 服务名（:Service 身份）。 */
    public List<Map<String, Object>> serviceNames() {
        return toList(neo4jClient.query(
                "MATCH (s:Service) WHERE s.serviceName IS NOT NULL RETURN s.projectPath AS projectPath, s.serviceName AS serviceName")
                .fetch().all());
    }

    /** 边统计：协议 × 置信度。 */
    public List<Map<String, Object>> remoteCallStats() {
        return toList(neo4jClient.query(
                "MATCH ()-[r:CALLS_REMOTE]->() RETURN r.protocol AS protocol, r.confidence AS confidence, count(*) AS count")
                .fetch().all());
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
