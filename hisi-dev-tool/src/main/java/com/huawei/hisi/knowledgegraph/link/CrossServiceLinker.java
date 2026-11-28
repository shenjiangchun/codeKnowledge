package com.huawei.hisi.knowledgegraph.link;

import com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.Endpoint;
import com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.Match;
import com.huawei.hisi.neo4j.repository.Neo4jOutboundCallRepository;
import com.huawei.hisi.neo4j.repository.Neo4jRemoteCallRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 跨服务弱依赖边的重算：从 Neo4j 读「出站调用 + 提供方入口 + 服务身份」，用 {@link CrossServiceMatcher} 匹配，
 * 先删后写落 {@code CALLS_REMOTE}。没对上的出站调用建占位节点并落 {@code UNRESOLVED} 边，调用链不断在代理方法上。
 *
 * <p>幂等：同样的输入重算得到同样的边。每天 0 点全量跑一次，项目增量刷新后对参与该项目的边局部重算。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CrossServiceLinker {

    private final Neo4jOutboundCallRepository outboundCallRepository;
    private final Neo4jRemoteCallRepository remoteCallRepository;

    /** 一次重算的结果。 */
    public record Result(int matched, int unresolved, int deleted, Map<String, Integer> byConfidence) {
    }

    /**
     * 重算跨服务弱依赖边：出站调用 × 所有已建图项目的提供方入口。
     * {@code onlyCallerProjects} 非空时只重算这些项目作为调用方的边（增量刷新后的局部重算）；
     * 为空时全局重算并清掉上一次建的占位节点。
     */
    public Result relink(List<String> onlyCallerProjects) {
        boolean global = onlyCallerProjects == null || onlyCallerProjects.isEmpty();
        List<Map<String, Object>> outbounds = global
                ? outboundCallRepository.findAllProjected()
                : outboundCallRepository.findByProjectPaths(onlyCallerProjects);
        List<Endpoint> endpoints = loadEndpoints();

        CrossServiceMatcher.Outcome outcome = CrossServiceMatcher.matchWithOutcome(outbounds, endpoints, loadServices());
        List<Match> matches = outcome.matches();
        int[] hits = outcome.hitCountPerOutbound();

        // ── 先删 ──
        long deleted = global ? deleteAll() : remoteCallRepository.deleteByCallerProjects(onlyCallerProjects);

        // ── 再写：匹配上的边 + 没对上的占位边 ──
        if (!matches.isEmpty()) {
            remoteCallRepository.createRemoteCalls(matches.stream().map(CrossServiceMatcher::toMap).toList());
        }
        List<Map<String, Object>> unresolved = new ArrayList<>();
        for (int i = 0; i < outbounds.size(); i++) {
            if (hits[i] == 0) unresolved.add(unresolvedEdge(outbounds.get(i)));
        }
        if (!unresolved.isEmpty()) {
            remoteCallRepository.createUnresolvedRemoteCalls(unresolved);
        }

        Map<String, Integer> byConfidence = new LinkedHashMap<>();
        for (Match m : matches) byConfidence.merge(m.confidence(), 1, Integer::sum);
        byConfidence.put(CrossServiceMatcher.UNRESOLVED, unresolved.size());
        log.info("[XService] relink scope={} outbounds={} endpoints={} → matched={} (EXACT={} INFERRED={} AMBIGUOUS={}) unresolved={} deleted={}",
                global ? "all" : onlyCallerProjects, outbounds.size(), endpoints.size(), matches.size(),
                byConfidence.getOrDefault(CrossServiceMatcher.EXACT, 0), byConfidence.getOrDefault(CrossServiceMatcher.INFERRED, 0),
                byConfidence.getOrDefault(CrossServiceMatcher.AMBIGUOUS, 0), unresolved.size(), deleted);
        return new Result(matches.size(), unresolved.size(), (int) deleted, byConfidence);
    }

    private List<Endpoint> loadEndpoints() {
        List<Endpoint> endpoints = new ArrayList<>();
        for (Map<String, Object> row : remoteCallRepository.findMatchableEndpoints()) {
            String topic = str(row.get("topic"));
            if (topic.isBlank() && "MQ_CONSUMER".equals(str(row.get("entryType")))) {
                topic = topicOfEntryKey(str(row.get("entryKey")));
            }
            endpoints.add(new Endpoint(str(row.get("projectPath")), str(row.get("serviceName")), str(row.get("entryType")),
                    str(row.get("entryId")), str(row.get("methodNodeId")), str(row.get("httpMethod")), str(row.get("path")),
                    str(row.get("rpcSignature")), str(row.get("rpcVersion")), str(row.get("rpcGroup")), topic.isBlank() ? null : topic));
        }
        return endpoints;
    }

    private Map<String, String> loadServices() {
        Map<String, String> services = new HashMap<>();
        remoteCallRepository.findServiceNames().forEach(r -> services.put(str(r.get("projectPath")), str(r.get("serviceName"))));
        return services;
    }

    private long deleteAll() {
        long before = remoteCallRepository.stats().stream().mapToLong(r -> ((Number) r.get("count")).longValue()).sum();
        remoteCallRepository.deleteAll();
        return before;
    }

    /** 未解析边：目标用占位节点，nodeId 稳定（同一条出站调用重算得到同一个占位）。 */
    private static Map<String, Object> unresolvedEdge(Map<String, Object> ob) {
        String proto = str(ob.get("protocol"));
        String target = "HTTP".equals(proto) ? verbOf(str(ob.get("httpMethod"))) + " " + str(ob.get("path"))
                : "MQ".equals(proto) ? str(ob.get("topic"))
                : str(ob.get("targetInterface")) + "." + str(ob.get("targetMethod")) + "(" + str(ob.get("paramTypes")) + ")";
        String service = str(ob.get("targetServiceName"));
        String qualifier = str(ob.get("version")).isEmpty() && str(ob.get("group")).isEmpty()
                ? "" : "|" + str(ob.get("version")) + "|" + str(ob.get("group"));
        Map<String, Object> m = new HashMap<>();
        m.put("callerId", str(ob.get("callerMethodNodeId")));
        m.put("calleeId", "external:" + proto + ":" + service + ":" + target + qualifier);
        m.put("methodName", target);
        m.put("className", "external." + proto.toLowerCase(java.util.Locale.ROOT));
        m.put("projectPath", service.isEmpty() ? "external" : service);
        m.put("protocol", proto);
        m.put("evidence", "unresolved:" + proto + " " + service + " " + target + qualifier);
        m.put("targetService", service.isEmpty() ? null : service);
        m.put("targetEndpoint", target);
        m.put("callLine", ob.get("callLine") == null ? 0 : ob.get("callLine"));
        return m;
    }

    private static String verbOf(String v) {
        return v == null || v.isBlank() ? "ANY" : v.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private static String topicOfEntryKey(String entryKey) {
        int c = entryKey == null ? -1 : entryKey.lastIndexOf(':');
        return c >= 0 && c < entryKey.length() - 1 ? entryKey.substring(c + 1).trim() : "";
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
