package com.huawei.hisi.knowledgegraph.link;

import com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.Endpoint;
import com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.Match;
import com.huawei.hisi.neo4j.repository.Neo4jRemoteCallRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨服务弱依赖边的重算：从 Neo4j 读「出站调用 + 提供方入口 + 服务身份」，用 {@link CrossServiceMatcher} 匹配，
 * 先删后写落 {@code CALLS_REMOTE}。没对上的出站调用建占位节点并落 {@code UNRESOLVED} 边，调用链不断在代理方法上。
 *
 * <p>幂等：同样的输入重算得到同样的边。每天 0 点全量跑一次，项目增量刷新后对参与该项目的边局部重算。
 * 删与写在同一个事务里：写到一半失败时回滚，不会出现「旧边删了、新边没写上」的空窗。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CrossServiceLinker {

    private final CrossServiceFactReader factReader;
    private final Neo4jRemoteCallRepository remoteCallRepository;

    /**
     * 一次重算的结果。
     *
     * @param matched    写进去的已解析边数
     * @param unresolved 占位边数（没对上任何入口，或对上了但提供方方法节点不存在）
     * @param degraded   对上了契约/路径、但提供方方法节点不在图里而降级成占位边的出站调用数（正常应为 0）
     * @param stale      调用方方法节点已不在图里的陈旧出站调用数（跳过不写）
     * @param selfCalls  本仓内自调用数（契约对得上，但提供方入口全在调用方自己的项目里）：不跨服务，不写边
     */
    public record Result(int matched, int unresolved, int degraded, int stale, int deleted,
                         Map<String, Integer> byConfidence, int selfCalls) {

        public Result(int matched, int unresolved, int degraded, int stale, int deleted, Map<String, Integer> byConfidence) {
            this(matched, unresolved, degraded, stale, deleted, byConfidence, 0);
        }
    }

    /**
     * 重算跨服务弱依赖边。
     *
     * <ul>
     *   <li>{@code onlyCallerProjects} 非空时只重算这些项目作为调用方的边（增量刷新后的局部重算）；
     *       为空时全局重算（调用方=全部）。</li>
     *   <li>{@code providerScope} 非空时提供方入口/服务身份只取这些项目（聚合项目范围：
     *       匹配只发生在范围内，范围外目标落 UNRESOLVED 占位边）；为空时提供方=全部（旧行为）。</li>
     * </ul>
     */
    @Transactional(transactionManager = "neo4jTransactionManager")
    public Result relink(List<String> onlyCallerProjects, List<String> providerScope) {
        boolean global = onlyCallerProjects == null || onlyCallerProjects.isEmpty();
        List<String> providers = providerScope == null ? List.of() : providerScope;
        List<Map<String, Object>> outbounds;
        try {
            outbounds = factReader.outboundCalls(global ? List.of() : onlyCallerProjects);
        } catch (Exception e) {
            throw new IllegalStateException("读取出站调用失败: " + e.getMessage(), e);
        }
        List<Endpoint> endpoints;
        try {
            endpoints = loadEndpoints(providers);
        } catch (Exception e) {
            throw new IllegalStateException("读取提供方入口失败: " + e.getMessage(), e);
        }
        Map<String, String> services = loadServices(providers);
        CrossServiceMatcher.Outcome outcome = CrossServiceMatcher.matchWithOutcome(outbounds, endpoints, services);
        List<Match> matches = outcome.matches();
        int[] hits = outcome.hitCountPerOutbound();

        // ── 落库前对账：两段写边 Cypher 都靠 MATCH 找调用方/目标方法节点，节点不在的行会被静默滤掉。
        //    匹配结果不等于写进去的结果，这里先把节点都查一遍，缺的降级成占位边而不是丢掉。 ──
        Set<String> existing = existingNodeIds(outbounds, matches);

        // ── 先删 ──
        long deleted;
        if (global) {
            deleted = countRemoteCalls();
            remoteCallRepository.deleteAll();
        } else {
            deleted = remoteCallRepository.deleteByCallerProjects(onlyCallerProjects);
        }
        remoteCallRepository.deleteOrphanPlaceholders();

        // ── 再写：匹配上的边 + 没对上的占位边 ──
        List<Map<String, Object>> resolvedRows = new ArrayList<>();
        List<Map<String, Object>> unresolvedRows = new ArrayList<>();
        int degraded = 0, stale = 0, selfCalls = 0, offset = 0;
        for (int i = 0; i < outbounds.size(); i++) {
            Map<String, Object> ob = outbounds.get(i);
            int n = hits[i];
            if (!existing.contains(str(ob.get("callerMethodNodeId")))) {
                stale += 1;
                offset += n;
                continue;
            }
            int writable = 0;
            for (int j = offset; j < offset + n; j++) {
                Match m = matches.get(j);
                if (existing.contains(m.calleeMethodNodeId())) {
                    resolvedRows.add(CrossServiceMatcher.toMap(m));
                    writable++;
                } else {
                    degraded++;
                    log.warn("[XService] 匹配上了但提供方方法节点不在图里，降级为占位边: {} -[{}]{}-> {} ({})",
                            m.callerMethodNodeId(), m.protocol(), m.confidence(), m.calleeMethodNodeId(), m.evidence());
                }
            }
            offset += n;
            if (writable == 0) {
                if (outcome.selfProvided()[i]) {
                    // 调用方自己就是提供方（本仓内自调用）：不是跨服务调用，不建占位边
                    selfCalls += 1;
                } else {
                    unresolvedRows.add(unresolvedEdge(ob));
                }
            }
        }
        if (stale > 0) {
            log.warn("[XService] {} 条出站调用的调用方方法节点已不在图里（陈旧数据，跳过；下次该项目全量建图会清理）", stale);
        }
        // 同一行上两次调用落到同一个目标方法时是同一条边（身份键 = 调用方 + 目标 + 调用行 + 协议）：
        // 写之前先按这个键去重并保留置信度高的，写进去的条数才与行数对得上
        resolvedRows = dedupe(resolvedRows, true);
        unresolvedRows = dedupe(unresolvedRows, false);
        long writtenResolved = resolvedRows.isEmpty() ? 0 : remoteCallRepository.createRemoteCalls(resolvedRows);
        long writtenUnresolved = unresolvedRows.isEmpty() ? 0 : remoteCallRepository.createUnresolvedRemoteCalls(unresolvedRows);
        if (writtenResolved != resolvedRows.size() || writtenUnresolved != unresolvedRows.size()) {
            // 对账之后仍然对不上 = 事务期间有并发写入改了节点；如实记下来并让这一轮整体失败，不做半截结果
            throw new IllegalStateException("跨服务边写入数与预期不一致: resolved " + writtenResolved + "/" + resolvedRows.size()
                    + ", unresolved " + writtenUnresolved + "/" + unresolvedRows.size());
        }

        Map<String, Integer> byConfidence = new LinkedHashMap<>();
        for (Map<String, Object> row : resolvedRows) byConfidence.merge(str(row.get("confidence")), 1, Integer::sum);
        byConfidence.put(CrossServiceMatcher.UNRESOLVED, unresolvedRows.size());
        log.info("[XService] relink scope={} outbounds={} endpoints={} → matched={} (EXACT={} INFERRED={} AMBIGUOUS={}) "
                        + "unresolved={} self={} degraded={} stale={} deleted={}",
                global ? "all" : onlyCallerProjects, outbounds.size(), endpoints.size(), writtenResolved,
                byConfidence.getOrDefault(CrossServiceMatcher.EXACT, 0), byConfidence.getOrDefault(CrossServiceMatcher.INFERRED, 0),
                byConfidence.getOrDefault(CrossServiceMatcher.AMBIGUOUS, 0), writtenUnresolved, selfCalls, degraded, stale, deleted);
        return new Result(resolvedRows.size(), unresolvedRows.size(), degraded, stale, (int) deleted, byConfidence, selfCalls);
    }

    /** 提供方入口：全局重算读全部；范围重算只读范围内的项目（匹配范围=聚合项目）。 */
    private List<Endpoint> loadEndpoints(List<String> projectScope) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (Map<String, Object> row : factReader.matchableEndpoints(projectScope)) {
            // 映射声明在接口上的 HTTP 入口（共享 API 的写法）只是契约，接口所在的模块不提供 HTTP 服务：
            // 不当成提供方参与匹配，否则纯 API 包会被「按路径推定」误认成目标
            if (Boolean.TRUE.equals(row.get("interfaceDeclared"))) continue;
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

    private Map<String, String> loadServices(List<String> projectScope) {
        Map<String, String> services = new HashMap<>();
        factReader.serviceNames(projectScope).forEach(r -> services.put(str(r.get("projectPath")), str(r.get("serviceName"))));
        return services;
    }

    /** 这一批边涉及到的 Method 节点里真实存在的（调用方 + 目标）。 */
    private Set<String> existingNodeIds(List<Map<String, Object>> outbounds, List<Match> matches) {
        Set<String> ids = new HashSet<>();
        outbounds.forEach(ob -> ids.add(str(ob.get("callerMethodNodeId"))));
        matches.forEach(m -> ids.add(m.calleeMethodNodeId()));
        ids.remove("");
        if (ids.isEmpty()) return ids;
        return new HashSet<>(remoteCallRepository.existingMethodNodeIds(new ArrayList<>(ids)));
    }

    private long countRemoteCalls() {
        return factReader.remoteCallStats().stream().mapToLong(r -> ((Number) r.get("count")).longValue()).sum();
    }

    /** 按边的身份键去重；{@code preferConfidence} 时保留置信度更高的一条（EXACT &gt; INFERRED &gt; AMBIGUOUS）。 */
    private static List<Map<String, Object>> dedupe(List<Map<String, Object>> rows, boolean preferConfidence) {
        Map<String, Map<String, Object>> kept = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = row.get("callerId") + "\u0001" + row.get("calleeId") + "\u0001"
                    + CrossServiceMatcher.callLineOf(row.get("callLine")) + "\u0001" + row.get("protocol");
            Map<String, Object> prev = kept.get(key);
            if (prev == null || (preferConfidence && rank(row.get("confidence")) > rank(prev.get("confidence")))) {
                kept.put(key, row);
            }
        }
        return new ArrayList<>(kept.values());
    }

    private static int rank(Object confidence) {
        return CrossServiceMatcher.EXACT.equals(confidence) ? 3 : CrossServiceMatcher.INFERRED.equals(confidence) ? 2 : 1;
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
        m.put("callLine", CrossServiceMatcher.callLineOf(ob.get("callLine")));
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
