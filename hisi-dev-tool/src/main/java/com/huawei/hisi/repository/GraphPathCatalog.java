package com.huawei.hisi.repository;

import com.huawei.hisi.utils.PathUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 图谱已收录文件路径目录（v6.0 team-platform 2.1 路径翻译层的大小写折叠映射）。
 *
 * <p>图谱里 {@code filePath} 存的是规范绝对路径（Windows 上建图时的大小写），而运行时送来的相对路径
 * 大小写可能与它不同（Windows 文件系统不敏感、服务器敏感）。这里按项目把已收录路径取成
 * {@code 小写规范路径 → 图谱里的规范路径} 的映射，翻译时用它折回真实大小写；不在映射里的路径即「未收录」。</p>
 *
 * <p>映射按 canonical_root 缓存，建图 / 增量建图处理完后由 {@link #evictAll()} 失效，另有 TTL 兜底
 * （覆盖不经建图队列的图谱变更）。</p>
 */
@Slf4j
@Component
public class GraphPathCatalog {

    /** 带 filePath + projectPath 的节点标签——「图谱已收录的文件」以此为准。 */
    static final List<String> FILE_LABELS = List.of(
            "Class", "Method", "Component", "DataModel", "ChurnNode");
    static final long TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_CACHED_PROJECTS = 32;

    private final Neo4jClient neo4jClient;
    private final long ttlMs;
    private final ConcurrentMap<String, Entry> cache = new ConcurrentHashMap<>();

    @Autowired
    public GraphPathCatalog(Neo4jClient neo4jClient) {
        this(neo4jClient, TTL_MS);
    }

    GraphPathCatalog(Neo4jClient neo4jClient, long ttlMs) {
        this.neo4jClient = neo4jClient;
        this.ttlMs = ttlMs;
    }

    /** 某项目的已收录路径快照：不可变，供并发读取。 */
    public static final class Snapshot {

        private static final Snapshot EMPTY = Snapshot.of(Set.of());

        private final Set<String> exact;
        private final Map<String, String> actualByFold;

        private Snapshot(Set<String> exact, Map<String, String> actualByFold) {
            this.exact = exact;
            this.actualByFold = actualByFold;
        }

        /** 由图谱已收录的规范路径建快照。 */
        public static Snapshot of(Collection<String> paths) {
            Set<String> exact = Set.copyOf(paths);
            Map<String, String> actualByFold = new HashMap<>(exact.size() * 2);
            for (String path : paths) {
                // 同一小写键对应多个大小写不同的路径（Linux 上确有可能）时取字典序最小的，保证结果稳定
                actualByFold.merge(fold(path), path, (a, b) -> a.compareTo(b) <= 0 ? a : b);
            }
            return new Snapshot(exact, Map.copyOf(actualByFold));
        }

        public int size() {
            return exact.size();
        }

        public boolean isEmpty() {
            return exact.isEmpty();
        }

        /** 该规范路径（任意大小写）是否已收录。 */
        public boolean contains(String canonicalPath) {
            return actualByFold.containsKey(fold(canonicalPath));
        }

        /**
         * 已收录则返回图谱里的规范路径（真实大小写），否则原样返回。
         * 逐字命中优先；只有大小写不同时才走折叠（服务器上确实存在仅大小写不同的两个文件时不会串）。
         */
        public String actualPath(String canonicalPath) {
            if (exact.contains(canonicalPath)) {
                return canonicalPath;
            }
            return actualByFold.getOrDefault(fold(canonicalPath), canonicalPath);
        }

        static String fold(String path) {
            return path.toLowerCase(Locale.ROOT);
        }
    }

    private record Entry(Snapshot snapshot, long loadedAtMs) {
    }

    /** 取某项目的快照；过期或未缓存时从图谱重新加载。图谱暂不可读时退回上一份快照。 */
    public Snapshot get(String canonicalRoot) {
        String root = PathUtils.normalize(canonicalRoot);
        long now = System.currentTimeMillis();
        Entry cached = cache.get(root);
        if (cached != null && now - cached.loadedAtMs() < ttlMs) {
            return cached.snapshot();
        }
        synchronized (this) {
            cached = cache.get(root);
            if (cached != null && now - cached.loadedAtMs() < ttlMs) {
                return cached.snapshot();
            }
            Snapshot snapshot;
            try {
                snapshot = load(root);
            } catch (RuntimeException e) {
                if (cached != null) {
                    log.warn("[PathCatalog] 图谱读取失败，沿用上一份快照: root={} error={}", root, e.getMessage());
                    return cached.snapshot();
                }
                throw e;
            }
            if (cache.size() >= MAX_CACHED_PROJECTS) {
                cache.clear();
            }
            cache.put(root, new Entry(snapshot, System.currentTimeMillis()));
            return snapshot;
        }
    }

    /** 图谱变更后调用（建图队列每处理完一个任务）：清掉全部快照，下次访问重新加载。 */
    public void evictAll() {
        cache.clear();
    }

    private Snapshot load(String root) {
        Set<String> paths = new HashSet<>();
        for (String label : FILE_LABELS) {
            paths.addAll(fetchIndexedPaths(label, root));
        }
        if (paths.isEmpty()) {
            log.warn("[PathCatalog] 图谱里没有该项目的已收录路径，请确认 canonical_root 与建图时的 projectPath 一致: root={}", root);
            return Snapshot.EMPTY;
        }
        log.info("[PathCatalog] 已加载已收录路径目录: root={} files={}", root, paths.size());
        return Snapshot.of(paths);
    }

    /** 某标签下该项目的已收录文件路径；单列出来便于测试替身（不用模拟 Neo4jClient 的流式调用链）。 */
    Collection<String> fetchIndexedPaths(String label, String root) {
        String cypher = "MATCH (n:" + label + ") WHERE n.projectPath = $root AND n.filePath IS NOT NULL "
                + "RETURN DISTINCT n.filePath AS filePath";
        return neo4jClient.query(cypher)
                .bind(root).to("root")
                .fetchAs(String.class)
                .mappedBy((typeSystem, record) -> record.get("filePath").asString())
                .all();
    }
}
