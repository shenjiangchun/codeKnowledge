package com.huawei.hisi.knowledgegraph.link;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 前端 → 后端 跨层匹配的纯算法：ApiClient 的 URI × 全部已建图后端的 HTTP 入口。
 *
 * <p>前后端往往不是一一对应（多后端模块同路径、网关前缀、多环境），所以不按「绑定」做精确对单，
 * 而是分层匹配、全部带置信度：
 * <ul>
 *   <li>{@code EXACT}——动词相等且路径模板逐段相等，且全库唯一；</li>
 *   <li>{@code AMBIGUOUS}——同上但多个后端入口同路径（大型项目的常态）：全部落库，不替用户挑；</li>
 *   <li>{@code INFERRED}——没有精确命中，但去掉 {@code /api} 前缀差异后唯一命中（网关前缀 / baseURL 差异）；</li>
 *   <li>没对上 → 调用方落 {@code UNRESOLVED} 占位边。</li>
 * </ul>
 */
public final class FrontendBackendMatcher {

    private FrontendBackendMatcher() {
    }

    public static final String EXACT = "EXACT";
    public static final String INFERRED = "INFERRED";
    public static final String AMBIGUOUS = "AMBIGUOUS";
    public static final String UNRESOLVED = "UNRESOLVED";

    /** 前端调用事实。 */
    public record Client(String id, String method, String url, String projectPath, String sourceFile) {
    }

    /** 后端入口事实（path 已拼 context-path、变量段已归一为 {}）。 */
    public record Entry(String entryId, String httpMethod, String path, String projectPath, String serviceName) {
    }

    /** 一条跨层边。 */
    public record Match(String clientId, String entryId, String method, String confidence, String evidence,
                        String targetService, String targetEndpoint) {
    }

    /** 结果：边 + 每个客户端的命中数（下标与输入对齐）。 */
    public record Outcome(List<Match> matches, int[] hitCountPerClient) {
    }

    /** 路径模板归一：{var}/${var}/{}（空花括号，后端已归一）→ :param，去前导 /api，保证前导 /。 */
    static String normPath(String path) {
        if (path == null) return "";
        String p = path.trim();
        p = p.replaceAll("\\$\\{[^}]*}", ":param").replaceAll("\\{[^}]*}", ":param");
        if (p.startsWith("/api/")) {
            p = p.substring(4);
        } else if (p.equals("/api")) {
            p = "";
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p;
    }

    /** 前端路径是否是后端路径的后缀（逐段相等，空段去掉）：后端多一段 context-path / 网关前缀时成立。 */
    private static boolean suffixMatch(String frontendPath, String backendPath) {
        List<String> f = segments(frontendPath);
        List<String> b = segments(backendPath);
        if (f.isEmpty() || f.size() > b.size()) return false;
        for (int i = 0; i < f.size(); i++) {
            if (!f.get(i).equals(b.get(b.size() - f.size() + i))) return false;
        }
        return true;
    }

    private static List<String> segments(String p) {
        List<String> out = new ArrayList<>();
        for (String s : p.split("/")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    public static Outcome match(List<Client> clients, List<Entry> entries) {
        // 索引：动词 + 路径 → 入口
        Map<String, List<Entry>> byVerbPath = new HashMap<>();
        for (Entry e : entries) {
            if (e.path() == null || e.path().isBlank()) continue;
            String key = verb(e.httpMethod()) + " " + normPath(e.path());
            byVerbPath.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }

        List<Match> out = new ArrayList<>();
        int[] hits = new int[clients.size()];
        for (int i = 0; i < clients.size(); i++) {
            Client c = clients.get(i);
            String verb = verb(c.method());
            String path = normPath(c.url());
            int before = out.size();

            // 1) 精确：动词 + 路径模板逐段相等
            List<Entry> exact = new ArrayList<>(byVerbPath.getOrDefault(verb + " " + path, List.of()));
            if (!exact.isEmpty()) {
                String confidence = exact.size() == 1 ? EXACT : AMBIGUOUS;
                for (Entry e : dedupe(exact)) {
                    out.add(new Match(c.id(), e.entryId(), verb, confidence,
                            confidence == EXACT ? "url:" + verb + " " + path
                                    : "ambiguous:" + dedupe(exact).size() + " backends share " + verb + " " + path,
                            e.serviceName(), verb + " " + e.path()));
                }
            } else {
                // 2) 推断：后端路径去掉一段或多段前缀（context-path / 网关前缀）后与前端路径逐段相等；
                //    后端动词 ANY 的入口也参与（动词本身不明确 → INFERRED 起步）
                List<Entry> tolerant = new ArrayList<>();
                for (Entry e : entries) {
                    String np = normPath(e.path());
                    if (np.equals(path)) continue;   // 精确已排除
                    if (verb.equals(verb(e.httpMethod())) && suffixMatch(path, np)) tolerant.add(e);
                    else if ("ANY".equals(verb(e.httpMethod())) && suffixMatch(path, np)) tolerant.add(e);
                }
                List<Entry> unique = dedupe(tolerant);
                if (!unique.isEmpty()) {
                    String confidence = unique.size() == 1 ? INFERRED : AMBIGUOUS;
                    for (Entry e : unique) {
                        out.add(new Match(c.id(), e.entryId(), verb, confidence,
                                confidence == INFERRED ? "path-suffix:" + verb + " " + path
                                        : "ambiguous:" + unique.size() + " backends share " + verb + " " + path,
                                e.serviceName(), verb + " " + e.path()));
                    }
                }
            }
            hits[i] = out.size() - before;
        }
        return new Outcome(out, hits);
    }

    private static List<Entry> dedupe(List<Entry> entries) {
        Map<String, Entry> byId = new LinkedHashMap<>();
        for (Entry e : entries) {
            byId.putIfAbsent(e.entryId(), e);
        }
        return new ArrayList<>(byId.values());
    }

    private static String verb(String method) {
        return method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
    }
}
