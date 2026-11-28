package com.huawei.hisi.ram.kg;

import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.ram.kg.dto.Bridge;
import com.huawei.hisi.ram.kg.dto.CallTreeNode;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.Impl;
import com.huawei.hisi.ram.kg.dto.MethodBodyInfo;
import com.huawei.hisi.ram.kg.dto.RemoteDep;
import com.huawei.hisi.ram.kg.dto.Seed;
import com.huawei.hisi.ram.kg.dto.SqlMapping;

import java.util.List;

public interface KgMcpClient {

    BridgeStats bridgeStats(String projectPath);

    BridgeStats bridgeStats(List<String> projectPaths);

    List<Seed> hybridSearch(String query, String projectPath, int limit);

    List<Seed> hybridSearch(String query, List<String> projectPaths, int limit);

    /** 类级语义检索（searchType=CLASS），返回类描述作为 Seed。 */
    List<Seed> classSearch(String query, String projectPath, int limit);

    /** Multi-project overload: class search across all given project paths. */
    List<Seed> classSearch(String query, List<String> projectPaths, int limit);

    /** 取某类的代表方法（入度最高）作为 Seed，返回 method nodeId 形式的 seed。 */
    List<Seed> representativeMethod(String className, String projectPath, int limit);

    /** Multi-project overload: representative method across all given project paths. */
    List<Seed> representativeMethod(String className, List<String> projectPaths, int limit);

    List<Entry> entryPoints(String projectPath, String entryType);

    /** Multi-project overload: entry points across all given project paths. */
    List<Entry> entryPoints(List<String> projectPaths, String entryType);

    List<Impl> implementations(String interfaceName, String projectPath);

    /** Multi-project overload: implementations across all given project paths. */
    List<Impl> implementations(String interfaceName, List<String> projectPaths);

    CallTreeNode calleesTree(String className, String methodName, String projectPath, int maxDepth);

    /** Multi-project overload: callees tree resolved against all given project paths. */
    CallTreeNode calleesTree(String className, String methodName, List<String> projectPaths, int maxDepth);

    List<Entry> rootEntries(String className, String methodName, String projectPath);

    /** Multi-project overload: root entries across all given project paths. */
    List<Entry> rootEntries(String className, String methodName, List<String> projectPaths);

    List<Entry> affecting(String className, String methodName, String projectPath, int maxDepth);

    /** Multi-project overload: upstream callers across all given project paths. */
    List<Entry> affecting(String className, String methodName, List<String> projectPaths, int maxDepth);

    List<Entry> downstream(String nodeId, String projectPath, int maxDepth);

    /** Multi-project overload: downstream callees across all given project paths. */
    List<Entry> downstream(String nodeId, List<String> projectPaths, int maxDepth);

    List<Bridge> feignChain(String serviceName, String projectPath);

    /** Multi-project overload: Feign bridges across all given project paths. */
    List<Bridge> feignChain(String serviceName, List<String> projectPaths);

    List<Bridge> mqChain(String topic, String projectPath);

    /** Multi-project overload: MQ bridges across all given project paths. */
    List<Bridge> mqChain(String topic, List<String> projectPaths);

    List<Bridge> bridges(String nodeId, String projectPath);

    /** Multi-project overload: bridges reachable from nodeId across all given project paths. */
    List<Bridge> bridges(String nodeId, List<String> projectPaths);

    List<SqlMapping> mybatisSql(String mapperInterface, String projectPath);

    /** Multi-project overload: MyBatis SQL mappings across all given project paths. */
    List<SqlMapping> mybatisSql(String mapperInterface, List<String> projectPaths);

    List<MethodBodyInfo> loadMethodBodies(List<String> nodeIds, String projectPath);

    /** Multi-project overload: load method bodies, scoping to any of the given project paths. */
    List<MethodBodyInfo> loadMethodBodies(List<String> nodeIds, List<String> projectPaths);

    List<Entry> rootEntryAncestors(List<String> nodeIds, String projectPath, int maxDepth);

    /** Multi-project overload: trace root entry ancestors across all given project paths. */
    List<Entry> rootEntryAncestors(List<String> nodeIds, List<String> projectPaths, int maxDepth);

    // ─────────────────────── 跨服务（CALLS_REMOTE 弱依赖边） ───────────────────────

    /**
     * 调用链能到达这个类（任一方法）的入口点。{@code crossService} 为 true 时沿 CALLS 与 CALLS_REMOTE，
     * 别的微服务隔着 Feign / Dubbo / HTTP / MQ 调进来的入口也算，不限定在 {@code projectPaths} 里；
     * 返回的 Entry 带所属项目 / 服务、HTTP 动词与路径模板。
     */
    default List<Entry> entriesAffectingClass(String className, List<String> projectPaths, boolean crossService) {
        return List.of();
    }

    /** 某方法的上游（谁会调到我）：CALLS 与 CALLS_REMOTE 的并集，跨服务时别的微服务的调用方也在里面。 */
    default List<Entry> upstream(String nodeId, int maxDepth) {
        return List.of();
    }

    /**
     * 调用了某个类（任一方法）的上游方法。{@code crossService} 为 true 时沿 CALLS 与 CALLS_REMOTE，
     * 别的微服务里隔着机机接口依赖到这个类的方法也算。
     */
    default List<Entry> callersOfClass(String className, String projectPath, int maxDepth, boolean crossService) {
        return affecting(className, "*", projectPath, maxDepth);
    }

    /** 某方法的跨服务依赖：它调出去的（OUT）与调进来的（IN），带协议与置信度。 */
    default List<RemoteDep> crossServiceDeps(String nodeId) {
        return List.of();
    }

    /**
     * Resolve LLM-provided path hints (file paths or class names) into actual
     * Neo4j projectPaths. Returns the set of unique projectPaths found.
     */
    default List<String> resolveProjectPaths(List<String> pathHints, List<String> classNames) {
        return pathHints;
    }
}
