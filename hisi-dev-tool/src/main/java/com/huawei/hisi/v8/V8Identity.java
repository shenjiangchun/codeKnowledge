package com.huawei.hisi.v8;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v8 项目/仓库身份注册表（2026-12-31 起）。
 *
 * <p>背景：v7 以前图谱节点属性/节点 ID、SQLite 路径表、REST/MCP 入参全部用「物理绝对路径」当作用域与身份。
 * v8 引入稳定标识：
 * <ul>
 *   <li>{@code sys_project.project_key}：项目稳定键（slug）；</li>
 *   <li>{@code sys_project_repository.repo_id}：仓库稳定 ID（{@code repo_<16hex>}，不随目录移动变化）；</li>
 *   <li>{@code path_id_mapping}：原始物理路径 → (project_id, repo_id) 映射表（迁移脚本写入）。</li>
 * </ul>
 *
 * <p>两种运行模式：
 * <ul>
 *   <li><b>id 模式</b>（迁移后的新库 / 全新 v8 库）：图谱与路径表里存的是 repo_id，作用域键 = repo_id；</li>
 *   <li><b>path 模式</b>（未迁移的旧库，兼容期）：作用域键仍是物理路径，保证旧数据开箱可用。</li>
 * </ul>
 * 对外入参统一接受：repo_id / project_id / project_key（或 {@code project:<key>}）/ 仓库物理路径，
 * 由 {@link #resolveScopes(List)} 归一化成当前模式下的作用域键列表；需要访问文件系统的地方用
 * {@link #fsPath(String)} 把作用域键/路径还原为物理目录。
 *
 * <p>单测里服务通常用临时路径直接构造而不启动 Spring，注册表为空 → 所有方法按「路径原样透传」工作。
 */
public final class V8Identity {

    private V8Identity() {
    }

    /** 一个仓库的身份信息。 */
    public record RepoInfo(String repoId, String projectId, String projectKey, String projectName,
                           String repositoryKey, String repositoryName, String canonicalRoot,
                           String gitBranchDefault, boolean primary) {
        public String scopeKey(boolean idMode) {
            return idMode ? repoId : normalize(canonicalRoot);
        }
    }

    private static final class Snapshot {
        final boolean idMode;
        final Map<String, RepoInfo> byRepoId;
        final Map<String, RepoInfo> byRootNorm;
        final Map<String, List<RepoInfo>> byProjectId;
        final Map<String, List<RepoInfo>> byProjectKey;
        final List<RepoInfo> all;

        Snapshot(boolean idMode, List<RepoInfo> repos) {
            this.idMode = idMode;
            Map<String, RepoInfo> rid = new LinkedHashMap<>();
            Map<String, RepoInfo> roots = new LinkedHashMap<>();
            Map<String, List<RepoInfo>> pid = new LinkedHashMap<>();
            Map<String, List<RepoInfo>> pkey = new LinkedHashMap<>();
            for (RepoInfo r : repos) {
                if (r.repoId() != null && !r.repoId().isBlank()) {
                    rid.put(r.repoId(), r);
                }
                if (r.canonicalRoot() != null && !r.canonicalRoot().isBlank()) {
                    roots.put(rootKey(r.canonicalRoot()), r);
                }
                if (r.projectId() != null && !r.projectId().isBlank()) {
                    pid.computeIfAbsent(r.projectId(), k -> new ArrayList<>()).add(r);
                }
                if (r.projectKey() != null && !r.projectKey().isBlank()) {
                    pkey.computeIfAbsent(r.projectKey().trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(r);
                }
            }
            this.byRepoId = Collections.unmodifiableMap(rid);
            this.byRootNorm = Collections.unmodifiableMap(roots);
            this.byProjectId = Collections.unmodifiableMap(pid);
            this.byProjectKey = Collections.unmodifiableMap(pkey);
            this.all = List.copyOf(repos);
        }

        static Snapshot empty() {
            return new Snapshot(false, List.of());
        }
    }

    private static volatile Snapshot snapshot = Snapshot.empty();
    /** 便于日志/测试确认当前注册表来源。 */
    private static volatile String loadedFrom = "";

    // ── 路径规范化 ────────────────────────────────────────────────

    /** 斜杠统一 + trim + 去末尾斜杠（保留盘符根）。不做大小写变换。 */
    public static String normalize(String path) {
        if (path == null) {
            return "";
        }
        String s = path.trim().replace('\\', '/');
        while (s.length() > 1 && s.endsWith("/") && !(s.length() == 3 && s.charAt(1) == ':')) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 用于匹配/去重的键：规范化 + 小写（Windows 路径大小写不敏感）。 */
    public static String rootKey(String path) {
        return normalize(path).toLowerCase(Locale.ROOT);
    }

    // ── 加载 / 刷新 ───────────────────────────────────────────────

    public static void loadFrom(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        loadFrom(jdbc, "");
    }

    public static synchronized void loadFrom(org.springframework.jdbc.core.JdbcTemplate jdbc, String sourceLabel) {
        boolean idMode = false;
        try {
            List<Map<String, Object>> meta = jdbc.queryForList(
                    "SELECT v FROM v8_meta WHERE k = 'identity_mode'");
            if (!meta.isEmpty() && meta.get(0).get("v") != null) {
                idMode = "id".equalsIgnoreCase(String.valueOf(meta.get(0).get("v")).trim());
            }
        } catch (Exception ignored) {
            // 未建 v8_meta：保持 path 模式
        }
        List<RepoInfo> repos = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT r.repo_id, r.project_id, p.project_key, p.name AS project_name,
                           r.repository_key, r.repository_name, r.canonical_root,
                           r.git_branch_default, r.is_primary
                    FROM sys_project_repository r
                    LEFT JOIN sys_project p ON p.id = r.project_id
                    ORDER BY r.id
                    """);
            for (Map<String, Object> row : rows) {
                repos.add(new RepoInfo(
                        str(row.get("repo_id")),
                        str(row.get("project_id")),
                        str(row.get("project_key")),
                        str(row.get("project_name")),
                        str(row.get("repository_key")),
                        str(row.get("repository_name")),
                        str(row.get("canonical_root")),
                        str(row.get("git_branch_default")),
                        row.get("is_primary") instanceof Number n && n.intValue() != 0));
            }
        } catch (Exception ignored) {
            // 旧库没有 sys_project_repository：空注册表（透传）
        }
        snapshot = new Snapshot(idMode, repos);
        loadedFrom = sourceLabel;
    }

    public static void reset() {
        snapshot = Snapshot.empty();
        loadedFrom = "";
    }

    public static boolean isLoaded() {
        return !snapshot.all.isEmpty();
    }

    public static boolean isIdMode() {
        return snapshot.idMode;
    }

    public static String loadedFrom() {
        return loadedFrom;
    }

    public static List<RepoInfo> allRepos() {
        return snapshot.all;
    }

    /**
     * 运行时数据质量校验：列出仓库根为空/非绝对路径/目录不存在等异常（不阻断启动，供启动日志与 /api/v8/identity 展示）。
     */
    public static List<String> dataQualityWarnings() {
        List<String> out = new ArrayList<>();
        Snapshot s = snapshot;
        for (RepoInfo r : s.all) {
            if (out.size() >= 50) {
                break;
            }
            String root = r.canonicalRoot();
            if (root == null || root.isBlank()) {
                out.add("仓库根为空: repoId=" + r.repoId() + " projectId=" + r.projectId());
                continue;
            }
            if (!V8PathRewriter.looksAbsolute(root)) {
                out.add("仓库根不是绝对路径: repoId=" + r.repoId() + " root=" + root);
                continue;
            }
            try {
                if (!java.nio.file.Files.isDirectory(java.nio.file.Path.of(normalize(root)))) {
                    out.add("仓库目录不存在: repoId=" + r.repoId() + " root=" + root);
                }
            } catch (Exception e) {
                out.add("仓库根路径非法: repoId=" + r.repoId() + " root=" + root);
            }
        }
        return out;
    }

    public static RepoInfo repoByRepoId(String repoId) {
        return repoId == null ? null : snapshot.byRepoId.get(repoId);
    }

    public static RepoInfo repoByPath(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        return snapshot.byRootNorm.get(rootKey(path));
    }

    public static List<RepoInfo> reposOfProject(String projectIdOrKey) {
        if (projectIdOrKey == null || projectIdOrKey.isBlank()) {
            return List.of();
        }
        String key = projectIdOrKey.trim();
        List<RepoInfo> byId = snapshot.byProjectId.get(key);
        if (byId != null) {
            return byId;
        }
        List<RepoInfo> byKey = snapshot.byProjectKey.get(key.toLowerCase(Locale.ROOT));
        return byKey == null ? List.of() : byKey;
    }

    public static String scopeOf(RepoInfo repo) {
        return repo == null ? null : repo.scopeKey(snapshot.idMode);
    }

    /** 作用域的展示名：优先仓库名，其次项目名，未登记时原样返回 token。 */
    public static String labelOfScope(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        String key = token.trim();
        RepoInfo r = snapshot.byRepoId.get(key);
        if (r == null) {
            r = repoByPath(key);
        }
        if (r == null) {
            return key;
        }
        if (r.repositoryName() != null && !r.repositoryName().isBlank()) {
            return r.repositoryName();
        }
        if (r.projectName() != null && !r.projectName().isBlank()) {
            return r.projectName();
        }
        return key;
    }

    /**
     * 给 agent 提示词用的作用域说明：token 本身 + 仓库/项目展示名 + 物理目录（若已登记）。
     * 多仓场景下让模型不必靠猜目录或反复列目录来找源码位置。
     */
    public static String describeScope(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        String key = token.trim();
        RepoInfo r = snapshot.byRepoId.get(key);
        if (r == null) {
            r = repoByPath(key);
        }
        if (r == null) {
            return key;
        }
        List<String> parts = new ArrayList<>();
        if (r.repositoryName() != null && !r.repositoryName().isBlank()) {
            parts.add("仓库 " + r.repositoryName());
        }
        if (r.projectName() != null && !r.projectName().isBlank()) {
            parts.add("项目 " + r.projectName());
        }
        if (r.canonicalRoot() != null && !r.canonicalRoot().isBlank()) {
            parts.add("物理路径 " + normalize(r.canonicalRoot()));
        }
        return parts.isEmpty() ? key : key + "（" + String.join("；", parts) + "）";
    }

    /** 仓库物理路径下的作用域键（id 模式返回 repo_id；path 模式/未知路径返回规范化路径）。 */
    public static String scopeKeyOfPath(String pathOrScope) {
        if (pathOrScope == null) {
            return "";
        }
        String token = pathOrScope.trim();
        if (token.isEmpty()) {
            return "";
        }
        if (snapshot.byRepoId.containsKey(token)) {
            return snapshot.idMode ? token : normalize(snapshot.byRepoId.get(token).canonicalRoot());
        }
        RepoInfo byRoot = repoByPath(token);
        if (byRoot != null) {
            return snapshot.idMode ? scopeOf(byRoot) : normalize(token);
        }
        return normalize(token);
    }

    // ── 作用域解析 ────────────────────────────────────────────────

    /** 解析单 token：repo_id / project_id / project_key / project:<key> / 物理路径。 */
    public static List<String> resolveTokens(Collection<String> tokens) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (tokens == null) {
            return new ArrayList<>();
        }
        for (String raw : tokens) {
            addToken(out, raw);
        }
        return new ArrayList<>(out);
    }

    /** 单值 + 列表合并解析（兼容 projectPath + projectPaths 风格的老签名）。 */
    public static List<String> resolveScopes(String single, List<String> list) {
        List<String> tokens = new ArrayList<>();
        if (single != null && !single.isBlank()) {
            tokens.add(single);
        }
        if (list != null) {
            tokens.addAll(list);
        }
        return resolveTokens(tokens);
    }

    /** 多参数解析：projectPath/projectPaths/projectId/projectIds/repoId/repoIds 统一归一化。 */
    public static List<String> resolveScopes(String projectPath, List<String> projectPaths,
                                             String projectId, List<String> projectIds,
                                             String repoId, List<String> repoIds) {
        List<String> tokens = new ArrayList<>();
        if (projectPath != null && !projectPath.isBlank()) tokens.add(projectPath);
        if (projectPaths != null) for (String p : projectPaths) if (p != null && !p.isBlank()) tokens.add(p);
        if (projectId != null && !projectId.isBlank()) tokens.add(projectId);
        if (projectIds != null) for (String p : projectIds) if (p != null && !p.isBlank()) tokens.add(p);
        if (repoId != null && !repoId.isBlank()) tokens.add(repoId);
        if (repoIds != null) for (String p : repoIds) if (p != null && !p.isBlank()) tokens.add("repo:" + p);
        return resolveTokens(tokens);
    }

    private static void addToken(LinkedHashSet<String> out, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String token = raw.trim();
        // 显式前缀
        if (token.startsWith("repo:")) {
            String id = token.substring("repo:".length()).trim();
            RepoInfo r = snapshot.byRepoId.get(id);
            if (r != null) {
                out.add(scopeOf(r));
                return;
            }
            // 允许 repo: 指向未知 id（测试/透传）
            out.add(id);
            return;
        }
        if (token.startsWith("project:")) {
            String key = token.substring("project:".length()).trim();
            List<RepoInfo> repos = reposOfProject(key);
            if (!repos.isEmpty()) {
                for (RepoInfo r : repos) {
                    out.add(scopeOf(r));
                }
                return;
            }
            out.add(normalize(key));
            return;
        }
        // repo_id
        RepoInfo byId = snapshot.byRepoId.get(token);
        if (byId != null) {
            out.add(scopeOf(byId));
            return;
        }
        // 物理路径（已知仓库根）
        RepoInfo byRoot = repoByPath(token);
        if (byRoot != null) {
            // path 模式保持输入大小写（旧图按建图时传入的路径为键，canonical_root 在 Windows 上被归一为小写）
            out.add(snapshot.idMode ? scopeOf(byRoot) : normalize(token));
            return;
        }
        // project_id / project_key
        List<RepoInfo> repos = reposOfProject(token);
        if (!repos.isEmpty()) {
            for (RepoInfo r : repos) {
                out.add(scopeOf(r));
            }
            return;
        }
        // 未知 token：原样规范化透传（单测临时路径、未登记目录、旧数据未迁移路径）
        out.add(normalize(token));
    }

    /**
     * 单仓语义的接口解析唯一作用域：多仓库项目 token 会抛 400（IllegalArgumentException）。
     * 空输入返回 null。
     */
    public static String resolveSingleScope(String... tokens) {
        List<String> list = new ArrayList<>();
        if (tokens != null) {
            for (String t : tokens) {
                if (t != null && !t.isBlank()) {
                    list.add(t);
                }
            }
        }
        return resolveSingleScopeList(list);
    }

    public static String resolveSingleScopeList(Collection<String> tokens) {
        List<String> resolved = resolveTokens(tokens);
        if (resolved.isEmpty()) {
            return null;
        }
        if (resolved.size() > 1) {
            throw new IllegalArgumentException(
                    "该接口只接受单个仓库：当前输入展开为多个仓库 " + resolved + "，请指定 repoId/repositoryKey（或一次只选一个仓库）");
        }
        return resolved.get(0);
    }

    // ── 物理路径解析 ──────────────────────────────────────────────

    /** 作用域键（repo_id 或路径）→ 物理目录；未知输入按规范化路径原样返回（兼容单测/旧库）。 */
    public static String fsPath(String scopeOrPath) {
        if (scopeOrPath == null) {
            return "";
        }
        String token = scopeOrPath.trim();
        if (token.isEmpty()) {
            return "";
        }
        RepoInfo byId = snapshot.byRepoId.get(token);
        if (byId != null && byId.canonicalRoot() != null && !byId.canonicalRoot().isBlank()) {
            return normalize(byId.canonicalRoot());
        }
        RepoInfo byRoot = repoByPath(token);
        if (byRoot != null && byRoot.canonicalRoot() != null && !byRoot.canonicalRoot().isBlank()) {
            return normalize(byRoot.canonicalRoot());
        }
        if (token.startsWith("repo:")) {
            RepoInfo r = snapshot.byRepoId.get(token.substring("repo:".length()).trim());
            if (r != null) {
                return normalize(r.canonicalRoot());
            }
        }
        return normalize(scopeOrPath);
    }

    public static java.nio.file.Path javaPath(String scopeOrPath) {
        return java.nio.file.Path.of(fsPath(scopeOrPath));
    }

    public static java.io.File file(String scopeOrPath) {
        return new java.io.File(fsPath(scopeOrPath));
    }

    public static List<String> fsPaths(Collection<String> scopesOrPaths) {
        List<String> out = new ArrayList<>();
        if (scopesOrPaths != null) {
            for (String s : scopesOrPaths) {
                if (s != null && !s.isBlank()) {
                    out.add(fsPath(s));
                }
            }
        }
        return out;
    }

    /**
     * 图谱里存储的文件路径（filePath / sourceFile / xmlFilePath 等）：
     * id 模式下写成 {@code repo_id/src/Main.java}（不再落物理绝对路径），
     * path 模式（未迁移旧库）保持历史行为（规范化绝对路径）。传入的绝对路径应是物理路径。
     */
    public static String storedFilePath(String scopeKey, String absolutePath) {
        String abs = normalize(absolutePath);
        if (abs.isEmpty()) {
            return abs;
        }
        if (!snapshot.idMode) {
            return abs;
        }
        String root = fsPath(scopeKey);
        if (root.isEmpty() || root.equals(normalize(scopeKey))) {
            // 未登记的路径/临时目录（单测等）：保持绝对路径，行为不变
            return abs;
        }
        String rootLower = root.toLowerCase(Locale.ROOT);
        String absLower = abs.toLowerCase(Locale.ROOT);
        if (absLower.equals(rootLower)) {
            return scopeKey;
        }
        String prefix = rootLower.endsWith("/") ? rootLower : rootLower + "/";
        if (absLower.startsWith(prefix)) {
            return scopeKey + abs.substring(root.length());
        }
        return abs;
    }

    /** storedFilePath 的逆操作：把 {@code repo_id/relative}（或普通路径）还原为物理路径。 */
    public static String physicalOfStored(String storedPathOrAbs) {
        if (storedPathOrAbs == null || storedPathOrAbs.isBlank()) {
            return storedPathOrAbs == null ? null : storedPathOrAbs;
        }
        String s = storedPathOrAbs.trim();
        int sep = Integer.MAX_VALUE;
        int slash = s.indexOf('/');
        int backslash = s.indexOf('\\');
        if (slash >= 0) {
            sep = Math.min(sep, slash);
        }
        if (backslash >= 0) {
            sep = Math.min(sep, backslash);
        }
        String head = sep == Integer.MAX_VALUE ? s : s.substring(0, sep);
        RepoInfo r = snapshot.byRepoId.get(head);
        if (r != null && r.canonicalRoot() != null && !r.canonicalRoot().isBlank()) {
            String root = normalize(r.canonicalRoot());
            if (sep == Integer.MAX_VALUE) {
                return root;
            }
            String rest = normalize(s.substring(head.length()));
            return rest.startsWith("/") ? root + rest : root + "/" + rest;
        }
        return normalize(s);
    }

    /** storedFilePath 的逆操作，直接返回 Path（用于读源码片段等）。 */
    public static java.nio.file.Path javaPathOfStored(String storedPathOrAbs) {
        return java.nio.file.Path.of(physicalOfStored(storedPathOrAbs));
    }

    // ── 身份生成与补全 ────────────────────────────────────────────

    public static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 由项目 + 仓库键生成确定性 repo_id（同一项目同一仓库重复计算一致）。 */
    public static String deterministicRepoId(String projectId, String repositoryKey) {
        return "repo_" + sha256Hex("v8|" + projectId + "|" + repositoryKey).substring(0, 16);
    }

    /** 由物理路径生成确定性 repo_id（迁移脚本给未绑定路径的自动项目用）。 */
    public static String deterministicRepoIdForPath(String path) {
        return "repo_" + sha256Hex("v8|path|" + rootKey(path)).substring(0, 16);
    }

    /** 由展示名/目录名生成项目稳定键 slug（小写字母数字连字符）。 */
    public static String slugify(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        s = s.replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "-");
        s = s.replaceAll("^-+|-+$", "");
        if (s.isEmpty()) {
            s = "project";
        }
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    /**
     * 补全既有库的身份字段（不改写任何路径值）：
     *  - sys_project 缺 project_key 的按 name 生成唯一 slug；
     *  - sys_project_repository 缺 repo_id 的生成确定性 repo_id。
     * 幂等。
     */
    public static synchronized void ensureIdentityRows(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        try {
            List<Map<String, Object>> projects = jdbc.queryForList(
                    "SELECT id, name FROM sys_project WHERE project_key IS NULL OR TRIM(project_key) = ''");
            for (Map<String, Object> row : projects) {
                String id = str(row.get("id"));
                String name = str(row.get("name"));
                String base = slugify(name == null || name.isBlank() ? id : name);
                String key = base;
                int n = 1;
                while (true) {
                    Integer cnt = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM sys_project WHERE project_key = ? AND id <> ?", Integer.class, key, id);
                    if (cnt == null || cnt == 0) {
                        break;
                    }
                    n++;
                    key = base + "-" + n;
                }
                jdbc.update("UPDATE sys_project SET project_key = ? WHERE id = ?", key, id);
            }
        } catch (Exception ignored) {
            // 旧库还没有 project_key 列
        }
        try {
            List<Map<String, Object>> repos = jdbc.queryForList(
                    "SELECT id, project_id, repository_key, canonical_root FROM sys_project_repository WHERE repo_id IS NULL OR TRIM(repo_id) = ''");
            for (Map<String, Object> row : repos) {
                long rowId = ((Number) row.get("id")).longValue();
                String projectId = str(row.get("project_id"));
                String repoKey = str(row.get("repository_key"));
                String root = str(row.get("canonical_root"));
                String rid = (root != null && !root.isBlank())
                        ? deterministicRepoIdForPath(root)
                        : deterministicRepoId(projectId, repoKey == null ? str(row.get("id")) : repoKey);
                try {
                    jdbc.update("UPDATE sys_project_repository SET repo_id = ? WHERE id = ?", rid, rowId);
                } catch (Exception rowError) {
                    // 单行失败不影响其它行（例如老库上残留的唯一索引冲突）
                    try {
                        String fallback = deterministicRepoId(projectId, repoKey == null ? str(row.get("id")) : repoKey);
                        jdbc.update("UPDATE sys_project_repository SET repo_id = ? WHERE id = ?", fallback, rowId);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
            // 旧库还没有 repo_id 列
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
