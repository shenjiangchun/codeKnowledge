package com.huawei.hisi.v8;

import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Value;
import org.neo4j.driver.summary.SummaryCounters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Neo4j 源库 → 空目标库的全量数据复制 + 路径→ID 重写（v8 初始化脚本核心）。
 *
 * <p>做法：
 * <ol>
 *   <li>检查目标库为空（有任何节点/关系则拒绝，脚本不会清空已有数据）；</li>
 *   <li>流式读取源库所有节点，把每个字符串属性/字符串列表按 {@link V8PathRewriter.Rules} 重写
 *       （{@code projectPath}、各类 ID、{@code filePath}/{@code sourceFile}/{@code xmlFilePath}、
 *       {@code callerMethodNodeId}/{@code methodNodeId}、{@code entryPoints} 等全部覆盖）；
 *       节点带临时标签 {@code __V8Src} 与临时属性 {@code _v8_src=源 elementId}；</li>
 *   <li>建临时索引，按关系类型批量匹配 {@code _v8_src} 恢复关系（属性同样重写）；</li>
 *   <li>清理临时标签/属性/索引；</li>
 *   <li>尽力复制源库约束与索引定义（失败仅告警；应用启动时 {@code Neo4jInitializer} 也会补建）。</li>
 * </ol>
 * 目标库必须为空，源库只读。
 */
public final class V8Neo4jMigrator {

    private static final Logger log = LoggerFactory.getLogger(V8Neo4jMigrator.class);

    public static final String TMP_LABEL = "__V8Src";
    public static final String TMP_PROP = "_v8_src";
    public static final String TMP_INDEX = "v8_migration_src_idx";

    private V8Neo4jMigrator() {
    }

    public record GraphCopyStats(long sourceNodes, long copiedNodes,
                                 long sourceRelationships, long copiedRelationships,
                                 long batches, long rewrittenProperties,
                                 int schemaStatementsCopied, List<String> warnings) {
    }

    /** 收集源库里出现过的所有 projectPath 值（节点 + 关系）。 */
    public static Set<String> collectProjectPaths(Driver source, String sourceDb) {
        Set<String> out = new TreeSet<>();
        SessionConfig cfg = dbConfig(sourceDb);
        try (Session session = source.session(cfg)) {
            collectPathValues(session,
                    "MATCH (n) WHERE n.projectPath IS NOT NULL RETURN DISTINCT n.projectPath AS p", out);
            collectPathValues(session,
                    "MATCH ()-[r]->() WHERE r.projectPath IS NOT NULL RETURN DISTINCT r.projectPath AS p", out);
        }
        return out;
    }

    private static void collectPathValues(Session session, String cypher, Set<String> out) {
        try {
            Result result = session.run(cypher);
            while (result.hasNext()) {
                Object v = result.next().get("p").asObject();
                if (v instanceof String s && !s.isBlank()) {
                    out.add(s.trim());
                }
            }
            result.consume();
        } catch (Exception e) {
            log.warn("[V8Neo4j] 收集 projectPath 失败（忽略）: {}", e.getMessage());
        }
    }

    public static GraphCopyStats copyAll(Driver source, String sourceDb,
                                         Driver target, String targetDb,
                                         V8PathRewriter.Rules rules, int batchSize) {
        int batch = Math.max(50, batchSize);
        List<String> warnings = new ArrayList<>();
        long sourceNodes = singleLong(source, sourceDb, "MATCH (n) RETURN count(n) AS c");
        long sourceRels = singleLong(source, sourceDb, "MATCH ()-[r]->() RETURN count(r) AS c");
        long targetNodes = singleLong(target, targetDb, "MATCH (n) RETURN count(n) AS c");
        long targetRels = singleLong(target, targetDb, "MATCH ()-[r]->() RETURN count(r) AS c");
        if (targetNodes > 0 || targetRels > 0) {
            throw new IllegalStateException("目标 Neo4j 库不是空库：现有节点 " + targetNodes
                    + " / 关系 " + targetRels + "。请指定一个空的 Neo4j 数据库（脚本不会清空已有数据）");
        }

        long[] rewrittenProps = {0};
        long batches = 0;

        // ── 1. 复制节点 ───────────────────────────────────────────
        long copiedNodes = 0;
        Map<String, List<Map<String, Object>>> nodeBatches = new LinkedHashMap<>();
        Map<String, String> labelClauses = new LinkedHashMap<>();
        try (Session src = source.session(dbConfig(sourceDb));
             Session dst = target.session(dbConfig(targetDb))) {
            Result result = src.run(
                    "MATCH (n) RETURN elementId(n) AS eid, labels(n) AS labels, properties(n) AS props");
            while (result.hasNext()) {
                Record rec = result.next();
                String eid = rec.get("eid").asString();
                List<String> labels = rec.get("labels").asList(v -> v.asString());
                Map<String, Object> props = rewriteProps(rec.get("props").asMap(), rules, rewrittenProps);
                props.remove(TMP_PROP);
                String key = String.join(",", new TreeSet<>(labels));
                labelClauses.computeIfAbsent(key, k -> labelClause(labels));
                List<Map<String, Object>> list = nodeBatches.computeIfAbsent(key, k -> new ArrayList<>());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("src", eid);
                row.put("props", props);
                list.add(row);
                if (list.size() >= batch) {
                    copiedNodes += flushNodes(dst, labelClauses.get(key), list);
                    batches++;
                }
            }
            result.consume();
            for (Map.Entry<String, List<Map<String, Object>>> e : nodeBatches.entrySet()) {
                if (!e.getValue().isEmpty()) {
                    copiedNodes += flushNodes(dst, labelClauses.get(e.getKey()), e.getValue());
                    batches++;
                }
            }
        }
        log.info("[V8Neo4j] 节点复制完成: {}/{}", copiedNodes, sourceNodes);

        // ── 2. 临时索引 + 复制关系 ─────────────────────────────────
        long copiedRels = 0;
        if (sourceRels > 0) {
            runRaw(target, targetDb,
                    "CREATE INDEX " + TMP_INDEX + " IF NOT EXISTS FOR (n:" + TMP_LABEL + ") ON (n." + TMP_PROP + ")");
            try {
                runRaw(target, targetDb, "CALL db.awaitIndexes(300)");
            } catch (Exception ignored) {
                // 老版本无此过程：忽略
            }
            Map<String, List<Map<String, Object>>> relBatches = new LinkedHashMap<>();
            try (Session src = source.session(dbConfig(sourceDb));
                 Session dst = target.session(dbConfig(targetDb))) {
                Result result = src.run(
                        "MATCH (a)-[r]->(b) RETURN type(r) AS t, elementId(a) AS a, elementId(b) AS b, properties(r) AS props");
                while (result.hasNext()) {
                    Record rec = result.next();
                    String type = rec.get("t").asString();
                    Map<String, Object> props = rewriteProps(rec.get("props").asMap(), rules, rewrittenProps);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("a", rec.get("a").asString());
                    row.put("b", rec.get("b").asString());
                    row.put("props", props);
                    List<Map<String, Object>> list = relBatches.computeIfAbsent(type, k -> new ArrayList<>());
                    list.add(row);
                    if (list.size() >= batch) {
                        copiedRels += flushRels(dst, type, list, warnings);
                        batches++;
                    }
                }
                result.consume();
                for (Map.Entry<String, List<Map<String, Object>>> e : relBatches.entrySet()) {
                    if (!e.getValue().isEmpty()) {
                        copiedRels += flushRels(dst, e.getKey(), e.getValue(), warnings);
                        batches++;
                    }
                }
            }
        }
        log.info("[V8Neo4j] 关系复制完成: {}/{}", copiedRels, sourceRels);

        // ── 3. 清理临时标签/属性/索引 ──────────────────────────────
        try {
            runRaw(target, targetDb, "DROP INDEX " + TMP_INDEX + " IF EXISTS");
        } catch (Exception e) {
            warnings.add("删除临时索引失败: " + e.getMessage());
        }
        long cleaned = 0;
        int guard = 0;
        while (guard++ < 100000) {
            long n = singleLong(target, targetDb,
                    "MATCH (n:" + TMP_LABEL + ") WITH n LIMIT 5000 REMOVE n:" + TMP_LABEL + ", n." + TMP_PROP
                            + " RETURN count(n) AS c");
            cleaned += n;
            if (n == 0) {
                break;
            }
        }
        log.info("[V8Neo4j] 临时标签/属性清理完成: {} 节点", cleaned);

        // ── 3.5 结构不变式校验：目标图谱所有 projectPath 必须是 repo_id（否则运行期按路径查空）──
        long unmappedNodes = singleLong(target, targetDb,
                "MATCH (n) WHERE n.projectPath IS NOT NULL AND NOT n.projectPath STARTS WITH 'repo_' RETURN count(n) AS c");
        long unmappedRels = singleLong(target, targetDb,
                "MATCH ()-[r]->() WHERE r.projectPath IS NOT NULL AND NOT r.projectPath STARTS WITH 'repo_' RETURN count(r) AS c");
        if (unmappedNodes > 0 || unmappedRels > 0) {
            throw new IllegalStateException("目标图谱仍有未映射为 repo_id 的 projectPath：节点 " + unmappedNodes
                    + " / 关系 " + unmappedRels + "（结构校验失败，已中止）");
        }
        long leftoverTmpNodes = singleLong(target, targetDb,
                "MATCH (n:" + TMP_LABEL + ") RETURN count(n) AS c");
        if (leftoverTmpNodes > 0) {
            throw new IllegalStateException("目标图谱仍有临时标签 " + TMP_LABEL + " 残留: " + leftoverTmpNodes + " 个节点");
        }

        // ── 4. 尽力复制约束与索引定义 ──────────────────────────────
        int schemaCopied = 0;
        schemaCopied += copySchema(source, sourceDb, target, targetDb, warnings, "CONSTRAINT");
        schemaCopied += copySchema(source, sourceDb, target, targetDb, warnings, "INDEX");

        return new GraphCopyStats(sourceNodes, copiedNodes, sourceRels, copiedRels, batches,
                rewrittenProps[0], schemaCopied, warnings);
    }

    private static long flushNodes(Session dst, String labelClause, List<Map<String, Object>> rows) {
        String labels = (labelClause == null || labelClause.isEmpty())
                ? ":" + TMP_LABEL
                : ":" + labelClause + ":" + TMP_LABEL;
        String cypher = "UNWIND $rows AS row CREATE (n" + labels + ") "
                + "SET n = row.props SET n." + TMP_PROP + " = row.src";
        Result r = dst.run(cypher, Map.of("rows", new ArrayList<>(rows)));
        r.consume();
        long created = rows.size();
        rows.clear();
        return created;
    }

    private static long flushRels(Session dst, String type, List<Map<String, Object>> rows, List<String> warnings) {
        String cypher = "UNWIND $rows AS row "
                + "MATCH (a:" + TMP_LABEL + " {" + TMP_PROP + ": row.a}) "
                + "MATCH (b:" + TMP_LABEL + " {" + TMP_PROP + ": row.b}) "
                + "CREATE (a)-[r:" + relType(type) + "]->(b) SET r += row.props";
        Result r = dst.run(cypher, Map.of("rows", new ArrayList<>(rows)));
        SummaryCounters counters = r.consume().counters();
        long created = counters.relationshipsCreated();
        if (created < rows.size()) {
            warnings.add("关系 " + type + " 有 " + (rows.size() - created) + " 条未匹配到源/目标端点（已跳过）");
        }
        rows.clear();
        return created;
    }

    private static Map<String, Object> rewriteProps(Map<String, Object> props, V8PathRewriter.Rules rules,
                                                    long[] counter) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : props.entrySet()) {
            Object original = e.getValue();
            Object rewritten = rules.rewriteProperty(e.getKey(), original);
            if (rewritten != original) {
                counter[0]++;
            }
            out.put(e.getKey(), rewritten);
        }
        return out;
    }

    private static String labelClause(List<String> labels) {
        if (labels == null || labels.isEmpty()) {
            return "";
        }
        return labels.stream().map(V8Neo4jMigrator::backtick).collect(Collectors.joining(":"));
    }

    private static String relType(String type) {
        return backtick(type);
    }

    private static String backtick(String ident) {
        return "`" + ident.replace("`", "``") + "`";
    }

    private static int copySchema(Driver source, String sourceDb, Driver target, String targetDb,
                                  List<String> warnings, String kind) {
        int copied = 0;
        List<String> statements = new ArrayList<>();
        try (Session src = source.session(dbConfig(sourceDb))) {
            String query = "CONSTRAINT".equals(kind)
                    ? "SHOW CONSTRAINTS YIELD name, createStatement RETURN name, createStatement"
                    : "SHOW INDEXES YIELD name, type, owningConstraint, createStatement "
                    + "RETURN name, type, owningConstraint, createStatement";
            try {
                Result r = src.run(query);
                while (r.hasNext()) {
                    Record rec = r.next();
                    if (rec.containsKey("type")) {
                        Value tv = rec.get("type");
                        String type = tv == null || tv.isNull() ? "" : tv.asString();
                        if ("LOOKUP".equalsIgnoreCase(type)) {
                            continue;
                        }
                        if (rec.containsKey("owningConstraint")) {
                            Value oc = rec.get("owningConstraint");
                            if (oc != null && !oc.isNull()) {
                                continue; // 约束自动创建的索引，随约束一起建
                            }
                        }
                    }
                    Value dv = rec.get("createStatement");
                    String ddl = dv == null || dv.isNull() ? null : dv.asString();
                    if (ddl != null && !ddl.isBlank()) {
                        statements.add(ddl.trim());
                    }
                }
                r.consume();
            } catch (Exception inner) {
                warnings.add("读取源库 " + kind + " 定义失败（跳过）: " + inner.getMessage());
                return 0;
            }
        } catch (Exception e) {
            warnings.add("读取源库 " + kind + " 定义失败（跳过）: " + e.getMessage());
            return 0;
        }
        Set<String> dedup = new LinkedHashSet<>(statements);
        for (String ddl : dedup) {
            try {
                runRaw(target, targetDb, ddl);
                copied++;
            } catch (Exception e) {
                warnings.add(kind + " 复制失败（应用启动会重建）: " + e.getMessage());
            }
        }
        return copied;
    }

    private static void runRaw(Driver driver, String db, String cypher) {
        try (Session session = driver.session(dbConfig(db))) {
            Result r = session.run(cypher);
            r.consume();
        }
    }

    private static long singleLong(Driver driver, String db, String cypher) {
        try (Session session = driver.session(dbConfig(db))) {
            Result r = session.run(cypher);
            long value = r.single().get("c").asLong();
            r.consume();
            return value;
        }
    }

    private static SessionConfig dbConfig(String db) {
        return (db == null || db.isBlank()) ? SessionConfig.builder().build() : SessionConfig.forDatabase(db.trim());
    }
}
