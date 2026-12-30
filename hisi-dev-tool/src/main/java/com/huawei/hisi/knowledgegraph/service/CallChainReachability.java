package com.huawei.hisi.knowledgegraph.service;

import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 2026-12-30 PERF-1：入口可达方法数的有界 BFS。
 *
 * <p>原查询 {@code MATCH (entry)-[:CALLS*0..50]->(m) RETURN COUNT(DISTINCT m)} 是变长路径模式，
 * Neo4j 按路径枚举（COUNT(DISTINCT) 不剪枝）：调用图有环/菱形时路径数指数爆炸——而它是
 * {@code /status} 的一部分，前端每次打开图谱页都会触发。这里改成按层 BFS + visited 去重：
 * 每层一条 {@code UNWIND $ids ... RETURN DISTINCT}，最多 {@code maxDepth} 层，
 * 语义与原查询一致（从入口方法沿出向 CALLS 0..maxDepth 跳可达的 Method 节点数，含入口自身）。</p>
 */
public final class CallChainReachability {

    private CallChainReachability() {
    }

    /**
     * @param session      Neo4j 会话
     * @param projectPaths 项目路径列表（入口点按 projectPath 过滤）
     * @param maxDepth     最大跳数（原 Cypher 为 0..50）
     * @return 可达方法节点数（含入口方法自身）
     */
    public static long countReachableMethods(Session session, List<String> projectPaths, int maxDepth) {
        if (projectPaths == null || projectPaths.isEmpty()) {
            return 0L;
        }
        Set<String> entryIds = new LinkedHashSet<>();
        forEachId(session, "MATCH (ep:EntryPoint) WHERE ep.projectPath IN $projectPaths "
                        + "RETURN DISTINCT ep.methodNodeId AS id",
                Map.of("projectPaths", projectPaths), entryIds);
        if (entryIds.isEmpty()) {
            return 0L;
        }

        // 零跳 = 入口方法自身；只统计真实存在的 Method 节点（与原查询 MATCH (entry:Method) 对齐）
        Set<String> frontier = new LinkedHashSet<>();
        forEachId(session, "MATCH (m:Method) WHERE m.nodeId IN $ids RETURN DISTINCT m.nodeId AS id",
                Map.of("ids", new ArrayList<>(entryIds)), frontier);
        Set<String> visited = new HashSet<>(frontier);

        for (int depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
            Map<String, Object> params = new HashMap<>();
            params.put("ids", new ArrayList<>(frontier));
            Set<String> candidates = new LinkedHashSet<>();
            forEachId(session, "UNWIND $ids AS id MATCH (m:Method {nodeId: id})-[:CALLS]->(n:Method) "
                    + "RETURN DISTINCT n.nodeId AS id", params, candidates);
            Set<String> next = new LinkedHashSet<>();
            for (String id : candidates) {
                if (visited.add(id)) {
                    next.add(id);
                }
            }
            frontier = next;
        }
        return visited.size();
    }

    private static void forEachId(Session session, String cypher, Map<String, Object> params, Set<String> target) {
        org.neo4j.driver.Result result = session.run(cypher, params);
        while (result.hasNext()) {
            addId(target, result.next());
        }
    }

    private static void addId(Set<String> target, Record r) {
        String id = idOf(r);
        if (id != null && !id.isBlank()) {
            target.add(id);
        }
    }

    private static String idOf(Record r) {
        if (r == null) {
            return null;
        }
        Value v = r.get("id");
        return v == null || v.isNull() ? null : v.asString(null);
    }
}
