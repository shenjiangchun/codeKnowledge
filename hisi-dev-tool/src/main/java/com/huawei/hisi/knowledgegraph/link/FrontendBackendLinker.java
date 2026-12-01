package com.huawei.hisi.knowledgegraph.link;

import com.huawei.hisi.knowledgegraph.link.FrontendBackendMatcher.Client;
import com.huawei.hisi.knowledgegraph.link.FrontendBackendMatcher.Entry;
import com.huawei.hisi.knowledgegraph.link.FrontendBackendMatcher.Match;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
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
 * 前端 → 后端 跨层弱依赖边的重算：ApiClient × 全部后端 HTTP 入口，分层匹配落 {@code CALLS_BACKEND}。
 *
 * <p>不再是「绑定」（配对记录 + 手动触发 + 单后端精确对单）：任何前端项目与任何后端项目都能匹配，
 * 同路径多后端全部落库标 AMBIGUOUS，没对上的落占位边标 UNRESOLVED。删与写同一事务，写数对账。
 * 每天 0 点全局重算；前端建图 / 后端建图完成后局部重算（后端变了要全局重算全部前端）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FrontendBackendLinker {

    private final FrontendBackendFactReader factReader;
    private final Neo4jApiClientNodeRepository apiClientNodeRepository;
    private final CrossServiceFactReader crossServiceFactReader;

    /** 一次重算的结果。 */
    public record Result(int matched, int unresolved, int degraded, int stale, int deleted,
                         Map<String, Integer> byConfidence) {
    }

    /**
     * 重算前端→后端跨层弱依赖边。
     *
     * <ul>
     *   <li>{@code onlyFrontendProjects} 非空时只重算这些前端项目的调用（建图后的局部重算）；为空时全局。</li>
     *   <li>{@code providerScope} 非空时后端入口只取这些项目（聚合项目范围：匹配只发生在范围内，
     *       范围外目标落 UNRESOLVED 占位边）；为空时后端入口=全部（旧行为）。</li>
     * </ul>
     */
    @Transactional(transactionManager = "neo4jTransactionManager")
    public Result relink(List<String> onlyFrontendProjects, List<String> providerScope) {
        boolean global = onlyFrontendProjects == null || onlyFrontendProjects.isEmpty();
        List<String> providers = providerScope == null ? List.of() : providerScope;
        List<Map<String, Object>> clients;
        List<Map<String, Object>> entries;
        try {
            clients = factReader.apiClients(global ? List.of() : onlyFrontendProjects);
            entries = factReader.httpEntryPoints(providers);
        } catch (Exception e) {
            throw new IllegalStateException("读取前后端事实失败: " + e.getMessage(), e);
        }

        List<Client> clientFacts = clients.stream().map(r -> new Client(
                str(r.get("id")), str(r.get("method")), str(r.get("url")),
                str(r.get("projectPath")), str(r.get("sourceFile")))).toList();
        List<Entry> entryFacts = entries.stream().map(r -> new Entry(
                str(r.get("entryId")), str(r.get("httpMethod")), str(r.get("path")),
                str(r.get("projectPath")), str(r.get("serviceName")))).toList();

        FrontendBackendMatcher.Outcome outcome = FrontendBackendMatcher.match(clientFacts, entryFacts);
        List<Match> matches = outcome.matches();
        int[] hits = outcome.hitCountPerClient();

        // 落库前对账：ApiClient 节点必须真实存在（提供方 EntryPoint 是 match 的候选，必然存在）
        Set<String> existingClients = new HashSet<>(apiClientNodeRepository.existingApiClientIds(
                clientFacts.stream().map(Client::id).filter(s -> !s.isEmpty()).distinct().toList()));

        long deleted;
        if (global) {
            deleted = factReader.callBackendStats().stream()
                    .mapToLong(r -> ((Number) r.get("count")).longValue()).sum();
            apiClientNodeRepository.deleteAllCallsBackend();
        } else {
            deleted = apiClientNodeRepository.deleteCallsBackendByFrontendProjects(onlyFrontendProjects);
        }
        apiClientNodeRepository.deleteOrphanExternalUrlEntries();

        List<Map<String, Object>> resolvedRows = new ArrayList<>();
        List<Map<String, Object>> unresolvedRows = new ArrayList<>();
        int degraded = 0, stale = 0, offset = 0;
        for (int i = 0; i < clientFacts.size(); i++) {
            Client c = clientFacts.get(i);
            int n = hits[i];
            if (!existingClients.contains(c.id())) {
                stale += 1;
                offset += n;
                continue;
            }
            if (n == 0) {
                unresolvedRows.add(unresolvedRow(c));
                continue;
            }
            for (int j = offset; j < offset + n; j++) {
                Match m = matches.get(j);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("apiClientId", m.clientId());
                row.put("entryId", m.entryId());
                row.put("method", m.method());
                row.put("confidence", m.confidence());
                row.put("evidence", m.evidence());
                resolvedRows.add(row);
            }
            offset += n;
        }

        long writtenResolved = resolvedRows.isEmpty() ? 0 : apiClientNodeRepository.createCallsBackendRelations(resolvedRows);
        long writtenUnresolved = unresolvedRows.isEmpty() ? 0 : apiClientNodeRepository.createUnresolvedCallsBackend(unresolvedRows);
        if (writtenResolved != resolvedRows.size() || writtenUnresolved != unresolvedRows.size()) {
            throw new IllegalStateException("跨层边写入数与预期不一致: resolved " + writtenResolved + "/" + resolvedRows.size()
                    + ", unresolved " + writtenUnresolved + "/" + unresolvedRows.size());
        }

        Map<String, Integer> byConfidence = new LinkedHashMap<>();
        for (Map<String, Object> row : resolvedRows) {
            byConfidence.merge(str(row.get("confidence")), 1, Integer::sum);
        }
        byConfidence.put(FrontendBackendMatcher.UNRESOLVED, unresolvedRows.size());
        log.info("[FbLink] relink scope={} clients={} endpoints={} → matched={} (EXACT={} INFERRED={} AMBIGUOUS={}) "
                        + "unresolved={} degraded={} stale={} deleted={}",
                global ? "all" : onlyFrontendProjects, clientFacts.size(), entryFacts.size(), resolvedRows.size(),
                byConfidence.getOrDefault(FrontendBackendMatcher.EXACT, 0),
                byConfidence.getOrDefault(FrontendBackendMatcher.INFERRED, 0),
                byConfidence.getOrDefault(FrontendBackendMatcher.AMBIGUOUS, 0),
                unresolvedRows.size(), degraded, stale, deleted);
        return new Result(resolvedRows.size(), unresolvedRows.size(), degraded, stale, (int) deleted, byConfidence);
    }

    /** 未解析占位边：entryId 稳定（同一调用重算得到同一个占位入口）。 */
    private static Map<String, Object> unresolvedRow(Client c) {
        String verb = c.method() == null || c.method().isBlank() ? "GET" : c.method().toUpperCase();
        String normalized = FrontendBackendMatcher.normPath(c.url());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("apiClientId", c.id());
        m.put("entryId", "external-url:" + verb + " " + normalized);
        m.put("method", verb);
        m.put("targetEndpoint", verb + " " + normalized);
        m.put("evidence", "unresolved:" + verb + " " + normalized);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
