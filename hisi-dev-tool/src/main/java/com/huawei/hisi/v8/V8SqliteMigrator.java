package com.huawei.hisi.v8;

import org.springframework.jdbc.core.JdbcTemplate;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SQLite 旧库 → v8 身份模型迁移（作用于已复制好的目标 SQLite，源库不动）。
 *
 * <p>步骤：
 * <ol>
 *   <li>补 v8 schema 增量（project_key / repo_id / path_id_mapping / v8_meta / 路径表新列）；</li>
 *   <li>补全旧项目的兼容仓库行与 project_key / repo_id；</li>
 *   <li>汇集两库（SQLite + 调用方传入的图谱 projectPath）里出现的全部旧物理路径；</li>
 *   <li>已知仓库按 canonical_root 归并，未登记的旧路径自动建项目 + 仓库（确定性 ID）；</li>
 *   <li>写 path_id_mapping；</li>
 *   <li>重写 SQLite 所有文本列中的旧路径（含 JSON、nodeId、item_key、report_json 等内嵌路径），
 *       保留 sys_project / sys_project_repository 等的物理路径字段不动；</li>
 *   <li>回填路径键表的 project_id / repo_id 列；</li>
 *   <li>写 v8_meta.identity_mode=id 并刷新注册表。</li>
 * </ol>
 */
public final class V8SqliteMigrator {

    private V8SqliteMigrator() {
    }

    /** 路径键表 → 作用域列名。 */
    public static final Map<String, String> PATH_TABLE_COLUMNS = new LinkedHashMap<>();

    static {
        PATH_TABLE_COLUMNS.put("generation_task", "project_path");
        PATH_TABLE_COLUMNS.put("kg_schedule", "project_path");
        PATH_TABLE_COLUMNS.put("glossary_term", "project_path");
        PATH_TABLE_COLUMNS.put("apm_session", "project_path");
        PATH_TABLE_COLUMNS.put("apm_test_case", "project_path");
        PATH_TABLE_COLUMNS.put("app_log_config", "project_path");
        PATH_TABLE_COLUMNS.put("architecture_diagnosis_snapshot", "scope");
        PATH_TABLE_COLUMNS.put("workbench_item", "project_path");
        PATH_TABLE_COLUMNS.put("team_debt_issue_map", "project_path");
        PATH_TABLE_COLUMNS.put("workbench_fix_run", "project_path");
        PATH_TABLE_COLUMNS.put("eval_case", "project_path");
    }

    /** 含旧路径列表的 JSON/文本列（迁移前用于收集旧路径，迁移时随通用文本重写处理）。 */
    private static final List<String[]> PATH_LIST_COLUMNS = List.of(
            new String[]{"agent_session", "project_paths"},
            new String[]{"project_group", "project_paths"}
    );

    /** 物理路径是事实源、绝不能改写成 ID 的列。 */
    private static final Map<String, Set<String>> PROTECTED_COLUMNS = Map.ofEntries(
            Map.entry("sys_project", Set.of("*")),
            Map.entry("sys_project_repository", Set.of("*")),
            Map.entry("remote_project", Set.of("local_path", "full_path", "ssh_key_path")),
            Map.entry("team_issue_attachment", Set.of("path")),
            Map.entry("agent_file_change", Set.of("path")),
            Map.entry("workbench_fix_run", Set.of("worktree_path")),
            Map.entry("fix_session", Set.of("worktree_path")),
            Map.entry("project_group", Set.of("project_paths")),
            Map.entry("app_config", Set.of("*")),
            Map.entry("path_id_mapping", Set.of("*")),
            Map.entry("v8_meta", Set.of("*")),
            Map.entry("schema_migration", Set.of("*"))
    );

    public record SqliteMigrationStats(int repositories, int autoProjects, int autoRepositories,
                                       int mappingRows, int pathRowsBackfilled,
                                       long rewrittenCells, Map<String, Long> rewrittenCellsByTable,
                                       String identityMode, List<String> warnings) {
    }

    /** 迁移目标 SQLite；extraOldPaths 来自源 Neo4j 图谱（projectPath 值）。 */
    public static SqliteMigrationStats migrate(JdbcTemplate jdbc, Collection<String> extraOldPaths,
                                               java.util.function.Consumer<String> log) {
        if (log == null) {
            log = s -> { };
        }
        V8Schema.ensureSchema(jdbc);
        backfillLegacyRepositories(jdbc, log);
        V8Identity.ensureIdentityRows(jdbc);
        V8Identity.loadFrom(jdbc, "v8-init");

        // 1. 已知仓库索引
        Map<String, RepoRow> byRootKey = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT r.repo_id, r.project_id, r.canonical_root, r.repository_name, r.git_branch_default
                FROM sys_project_repository r WHERE r.canonical_root IS NOT NULL
                """)) {
            String root = str(row.get("canonical_root"));
            String repoId = str(row.get("repo_id"));
            if (root == null || root.isBlank() || repoId == null || repoId.isBlank()) {
                continue;
            }
            byRootKey.putIfAbsent(V8Identity.rootKey(root), new RepoRow(repoId, str(row.get("project_id")),
                    str(row.get("repository_name")), root));
        }
        int knownRepos = byRootKey.size();

        // 2. 汇集全部旧路径
        Set<String> rawPaths = new LinkedHashSet<>();
        for (RepoRow r : byRootKey.values()) {
            rawPaths.add(r.canonicalRoot);
        }
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT canonical_root FROM sys_project WHERE canonical_root IS NOT NULL")) {
                addCandidate(rawPaths, str(row.get("canonical_root")));
            }
        } catch (Exception ignored) {
        }
        for (Map.Entry<String, String> e : PATH_TABLE_COLUMNS.entrySet()) {
            String table = e.getKey();
            String column = e.getValue();
            if (!tableExists(jdbc, table) || !columnExists(jdbc, table, column)) {
                continue;
            }
            try {
                for (Map<String, Object> row : jdbc.queryForList(
                        "SELECT DISTINCT \"" + column + "\" AS v FROM \"" + table + "\"")) {
                    addCandidate(rawPaths, str(row.get("v")));
                }
            } catch (Exception ex) {
                log.accept("[V8Sqlite] 读取 " + table + "." + column + " 失败（忽略）: " + ex.getMessage());
            }
        }
        for (String[] tc : PATH_LIST_COLUMNS) {
            if (!tableExists(jdbc, tc[0]) || !columnExists(jdbc, tc[0], tc[1])) {
                continue;
            }
            try {
                for (Map<String, Object> row : jdbc.queryForList(
                        "SELECT DISTINCT \"" + tc[1] + "\" AS v FROM \"" + tc[0] + "\"")) {
                    for (String p : parsePathList(str(row.get("v")))) {
                        addCandidate(rawPaths, p);
                    }
                }
            } catch (Exception ex) {
                log.accept("[V8Sqlite] 读取 " + tc[0] + "." + tc[1] + " 失败（忽略）: " + ex.getMessage());
            }
        }
        if (extraOldPaths != null) {
            for (String p : extraOldPaths) {
                addCandidate(rawPaths, p);
            }
        }

        // 3. 未登记旧路径 → 自动建项目 + 仓库
        int autoProjects = 0;
        int autoRepos = 0;
        Map<String, String> rawToRepoId = new LinkedHashMap<>();
        Map<String, String> repoIdToProjectId = new LinkedHashMap<>();
        for (RepoRow r : byRootKey.values()) {
            repoIdToProjectId.put(r.repoId, r.projectId);
        }
        List<String> sortedRaw = new ArrayList<>(rawPaths);
        sortedRaw.sort((a, b) -> Integer.compare(b.length(), a.length()));
        for (String raw : sortedRaw) {
            String rk = V8Identity.rootKey(raw);
            RepoRow repo = byRootKey.get(rk);
            if (repo == null) {
                AutoRepo auto = createAutoRepo(jdbc, raw, rk, log);
                if (auto.createdProject()) {
                    autoProjects++;
                }
                autoRepos++;
                repo = auto.repo();
                byRootKey.put(rk, repo);
                repoIdToProjectId.put(repo.repoId(), repo.projectId());
            }
            rawToRepoId.put(raw, repo.repoId());
        }
        log.accept("[V8Sqlite] 旧路径 " + rawPaths.size() + " 个：已知仓库 " + knownRepos
                + "，自动建项目 " + autoProjects + " 个/仓库 " + autoRepos + " 个");

        // 4. path_id_mapping
        int mappingRows = 0;
        for (Map.Entry<String, String> e : rawToRepoId.entrySet()) {
            String raw = e.getKey();
            String repoId = e.getValue();
            String projectId = repoIdToProjectId.get(repoId);
            jdbc.update("""
                    INSERT OR REPLACE INTO path_id_mapping (old_path, normalized_path, project_id, repo_id)
                    VALUES (?, ?, ?, ?)
                    """, raw, V8Identity.normalize(raw), projectId, repoId);
            mappingRows++;
        }

        // 5. 文本重写
        V8PathRewriter.Rules rules = V8PathRewriter.build(rawToRepoId);
        log.accept("[V8Sqlite] 重写规则 " + rules.patternCount() + " 条（含大小写/分隔符变体）");
        Map<String, Long> changedByTable = new LinkedHashMap<>();
        long rewrittenCells = rewriteAllText(jdbc, rules, changedByTable, log);

        // 6. 回填 project_id / repo_id
        int backfilled = backfillScopeColumns(jdbc, rawToRepoId, repoIdToProjectId);
        log.accept("[V8Sqlite] 路径键表回填 project_id/repo_id: " + backfilled + " 行");

        // 7. v8_meta
        jdbc.update("INSERT OR REPLACE INTO v8_meta (k, v) VALUES ('identity_mode', 'id')");
        jdbc.update("INSERT OR REPLACE INTO v8_meta (k, v) VALUES ('migrated_at', ?)",
                LocalDateTime.now().toString());
        jdbc.update("INSERT OR REPLACE INTO v8_meta (k, v) VALUES ('mapping_rows', ?)", String.valueOf(mappingRows));
        V8Identity.loadFrom(jdbc, "v8-init");

        // 8. 迁移后数据质量校验（结构不变式硬失败 + 数据质量告警写入报告）
        validateMigratedPathTables(jdbc, rawToRepoId);
        List<String> warnings = collectDataQualityWarnings(jdbc, rawToRepoId);
        for (String w : warnings) {
            log.accept("[V8Sqlite][数据质量告警] " + w);
        }

        return new SqliteMigrationStats(byRootKey.size(), autoProjects, autoRepos, mappingRows, backfilled,
                rewrittenCells, changedByTable, "id", List.copyOf(warnings));
    }

    /** 结构不变式：所有路径键表（project_path/scope）中不能再残留任何旧物理路径（否则运行期会查空）。 */
    private static void validateMigratedPathTables(JdbcTemplate jdbc, Map<String, String> rawToRepoId) {
        Set<String> oldRootKeys = new LinkedHashSet<>();
        for (String raw : rawToRepoId.keySet()) {
            oldRootKeys.add(V8Identity.rootKey(raw));
        }
        for (Map.Entry<String, String> e : PATH_TABLE_COLUMNS.entrySet()) {
            String table = e.getKey();
            String column = e.getValue();
            if (!tableExists(jdbc, table) || !columnExists(jdbc, table, column)) {
                continue;
            }
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT DISTINCT \"" + column + "\" AS v FROM \"" + table + "\"")) {
                String v = str(row.get("v"));
                if (v == null || v.isBlank()) {
                    continue;
                }
                for (String part : v.split(",")) {
                    String seg = part.trim();
                    if (!seg.isEmpty() && oldRootKeys.contains(V8Identity.rootKey(seg))) {
                        throw new IllegalStateException("迁移后路径键表仍残留旧物理路径: " + table + "." + column
                                + " = " + v + "（结构校验失败，已中止）");
                    }
                }
            }
        }
    }

    /** 数据质量告警（不中止迁移，写入报告供远端迁移后核对）：非绝对路径、仓库根目录不存在等。 */
    private static List<String> collectDataQualityWarnings(JdbcTemplate jdbc, Map<String, String> rawToRepoId) {
        List<String> out = new ArrayList<>();
        int nonAbs = 0;
        for (Map.Entry<String, String> e : rawToRepoId.entrySet()) {
            if (!V8PathRewriter.looksAbsolute(e.getKey()) && nonAbs++ < 20) {
                out.add("旧路径不是绝对路径（历史遗留数据，已按精确映射建仓库）: " + e.getKey() + " -> " + e.getValue());
            }
        }
        int missing = 0;
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT repo_id, canonical_root FROM sys_project_repository ORDER BY id")) {
                String repoId = str(row.get("repo_id"));
                String root = str(row.get("canonical_root"));
                if (root == null || root.isBlank()) {
                    if (out.size() < 80) out.add("仓库根为空: repoId=" + repoId);
                    continue;
                }
                if (!V8PathRewriter.looksAbsolute(root)) {
                    if (out.size() < 80) out.add("仓库根不是绝对路径: repoId=" + repoId + " root=" + root);
                    continue;
                }
                try {
                    if (!Files.isDirectory(Path.of(V8Identity.normalize(root))) && missing++ < 20) {
                        out.add("仓库目录不存在（图谱/历史数据仍按该路径登记）: repoId=" + repoId + " root=" + root);
                    }
                } catch (Exception ex) {
                    if (out.size() < 80) out.add("仓库根路径非法: repoId=" + repoId + " root=" + root);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private record RepoRow(String repoId, String projectId, String repositoryName, String canonicalRoot) {
    }

    private record AutoRepo(RepoRow repo, boolean createdProject) {
    }

    private static AutoRepo createAutoRepo(JdbcTemplate jdbc, String rawPath, String rootKey,
                                           java.util.function.Consumer<String> log) {
        String normalized = V8Identity.normalize(rawPath);
        String repoId = V8Identity.deterministicRepoIdForPath(normalized);
        // 先按确定性 repoId / canonical_root 找已有行（幂等重跑）
        List<Map<String, Object>> existing = jdbc.queryForList("""
                SELECT r.repo_id, r.project_id, r.repository_name, r.canonical_root
                FROM sys_project_repository r WHERE r.repo_id = ?
                """, repoId);
        if (!existing.isEmpty()) {
            Map<String, Object> row = existing.get(0);
            return new AutoRepo(new RepoRow(repoId, str(row.get("project_id")),
                    str(row.get("repository_name")), str(row.get("canonical_root"))), false);
        }
        String projectId = "v8proj-" + V8Identity.sha256Hex("v8|auto|" + rootKey).substring(0, 12);
        String seg = lastSegment(normalized);
        if (seg.isBlank()) {
            seg = normalized;
        }
        String projectName = seg.length() > 80 ? seg.substring(0, 80) : seg;
        boolean createdProject = false;
        Integer pCount = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project WHERE id = ?", Integer.class, projectId);
        if (pCount == null || pCount == 0) {
            String key = uniqueProjectKey(jdbc, V8Identity.slugify(projectName));
            jdbc.update("""
                    INSERT INTO sys_project (id, name, codehub_url, canonical_root, git_branch_default,
                                             created_by, visibility, project_key)
                    VALUES (?, ?, NULL, ?, 'master', 'v8-migration', 'TEAM', ?)
                    """, projectId, projectName, normalized, key);
            createdProject = true;
            log.accept("[V8Sqlite] 自动建项目 " + projectId + " (" + projectName + ") key=" + key + " root=" + normalized);
        }
        String repoKey = V8Identity.sha256Hex(rootKey);
        jdbc.update("""
                INSERT OR IGNORE INTO sys_project_repository
                    (project_id, repository_key, repository_name, canonical_root, git_branch_default,
                     is_primary, repo_id)
                VALUES (?, ?, ?, ?, 'master', 1, ?)
                """, projectId, repoKey, projectName, normalized, repoId);
        return new AutoRepo(new RepoRow(repoId, projectId, projectName, normalized), createdProject);
    }

    private static String uniqueProjectKey(JdbcTemplate jdbc, String base) {
        String key = base;
        int n = 1;
        while (true) {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project WHERE project_key = ?", Integer.class, key);
            if (cnt == null || cnt == 0) {
                return key;
            }
            n++;
            key = base + "-" + n;
        }
    }

    private static String lastSegment(String normalizedPath) {
        String s = normalizedPath == null ? "" : normalizedPath.trim();
        while (s.endsWith("/") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        int idx = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String seg = idx >= 0 ? s.substring(idx + 1) : s;
        if (seg.length() > 2 && seg.charAt(1) == ':') {
            seg = seg.substring(2);
        }
        return seg;
    }

    /** 旧单仓项目回填兼容主仓（与启动迁移同一规则，迁移脚本可独立运行）。 */
    private static void backfillLegacyRepositories(JdbcTemplate jdbc, java.util.function.Consumer<String> log) {
        if (!tableExists(jdbc, "sys_project") || !tableExists(jdbc, "sys_project_repository")) {
            return;
        }
        List<Map<String, Object>> projects = jdbc.queryForList(
                "SELECT id, name, codehub_url, canonical_root, git_branch_default, project_key FROM sys_project "
                        + "WHERE canonical_root IS NOT NULL AND TRIM(canonical_root) <> ''");
        int backfilled = 0;
        for (Map<String, Object> row : projects) {
            String projectId = str(row.get("id"));
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM sys_project_repository WHERE project_id = ?", Integer.class, projectId);
            if (count != null && count > 0) {
                continue;
            }
            String root = V8Identity.normalize(str(row.get("canonical_root")));
            if (root.isBlank()) {
                continue;
            }
            String key = V8Identity.sha256Hex(V8Identity.rootKey(root));
            String repoId = V8Identity.deterministicRepoIdForPath(root);
            String name = str(row.get("name"));
            jdbc.update("""
                    INSERT OR IGNORE INTO sys_project_repository
                        (project_id, repository_key, repository_name, codehub_url, canonical_root,
                         git_branch_default, is_primary, repo_id)
                    VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                    """, projectId, key, name, row.get("codehub_url"), root,
                    row.get("git_branch_default") == null ? "master" : str(row.get("git_branch_default")), repoId);
            backfilled++;
        }
        if (backfilled > 0) {
            log.accept("[V8Sqlite] 旧单仓项目回填兼容仓库 " + backfilled + " 条");
        }
    }

    private static long rewriteAllText(JdbcTemplate jdbc, V8PathRewriter.Rules rules,
                                       Map<String, Long> changedByTable,
                                       java.util.function.Consumer<String> log) {
        if (rules.patternCount() == 0) {
            return 0;
        }
        long total = 0;
        Set<String> virtualTables = virtualTableNames(jdbc);
        for (Map<String, Object> t : jdbc.queryForList(
                "SELECT name, sql FROM sqlite_master WHERE type = 'table' ORDER BY name")) {
            String table = str(t.get("name"));
            String sql = str(t.get("sql"));
            if (table == null || table.isEmpty() || table.startsWith("sqlite_")) {
                continue;
            }
            if (PROTECTED_COLUMNS.containsKey(table) && PROTECTED_COLUMNS.get(table).contains("*")) {
                continue;
            }
            if (sql != null && sql.toLowerCase(Locale.ROOT).contains("without rowid")) {
                continue; // 本项目无 WITHOUT ROWID 表；保守跳过
            }
            if (isVirtualTableOrShadow(table, sql, virtualTables)) {
                continue;
            }
            Set<String> protectedCols = PROTECTED_COLUMNS.getOrDefault(table, Set.of());
            List<String> textCols = new ArrayList<>();
            for (Map<String, Object> c : jdbc.queryForList("PRAGMA table_info(\"" + table + "\")")) {
                String col = str(c.get("name"));
                String type = str(c.get("type"));
                if (col == null || protectedCols.contains(col)) {
                    continue;
                }
                String up = type == null ? "" : type.toUpperCase(Locale.ROOT);
                if (up.contains("INT") || up.contains("REAL") || up.contains("FLOA") || up.contains("DOUB")
                        || up.contains("NUM") || up.contains("BLOB")) {
                    continue;
                }
                textCols.add(col);
            }
            if (textCols.isEmpty()) {
                continue;
            }
            long changed = rewriteTable(jdbc, table, textCols, rules);
            if (changed > 0) {
                changedByTable.put(table, changed);
                total += changed;
            }
        }
        log.accept("[V8Sqlite] 文本重写完成: " + total + " 个单元格，涉及 " + changedByTable.size() + " 张表");
        return total;
    }

    private static long rewriteTable(JdbcTemplate jdbc, String table, List<String> cols,
                                     V8PathRewriter.Rules rules) {
        String qTable = quoteIdent(table);
        String colSelect = cols.stream().map(c -> quoteIdent(c)).reduce((a, b) -> a + ", " + b).orElse("");
        long lastRowId = Long.MIN_VALUE;
        long changed = 0;
        int page = 2000;
        while (true) {
            List<Map<String, Object>> rows;
            if (lastRowId == Long.MIN_VALUE) {
                rows = jdbc.queryForList("SELECT rowid AS __v8_rid, " + colSelect + " FROM " + qTable
                        + " ORDER BY rowid LIMIT " + page);
            } else {
                rows = jdbc.queryForList("SELECT rowid AS __v8_rid, " + colSelect + " FROM " + qTable
                        + " WHERE rowid > ? ORDER BY rowid LIMIT " + page, lastRowId);
            }
            if (rows.isEmpty()) {
                break;
            }
            List<Object[]> updates = new ArrayList<>();
            List<String> updateCols = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                lastRowId = ((Number) row.get("__v8_rid")).longValue();
                for (String col : cols) {
                    Object val = row.get(col);
                    if (!(val instanceof String s)) {
                        continue;
                    }
                    String rw = rewriteCell(table, col, rules, s);
                    if (!rw.equals(s)) {
                        Object[] args = new Object[2];
                        args[0] = rw;
                        args[1] = lastRowId;
                        updates.add(new Object[]{col, rw, lastRowId});
                        changed++;
                    }
                }
            }
            if (!updates.isEmpty()) {
                for (Object[] u : updates) {
                    jdbc.update("UPDATE " + qTable + " SET " + quoteIdent((String) u[0]) + " = ? WHERE rowid = ?",
                            u[1], u[2]);
                }
            }
            if (rows.size() < page) {
                break;
            }
        }
        return changed;
    }

    private static int backfillScopeColumns(JdbcTemplate jdbc, Map<String, String> rawToRepoId,
                                            Map<String, String> repoIdToProjectId) {
        int total = 0;
        Set<String> repoIds = new LinkedHashSet<>(rawToRepoId.values());
        for (Map.Entry<String, String> e : PATH_TABLE_COLUMNS.entrySet()) {
            String table = e.getKey();
            String scopeCol = e.getValue();
            if (!tableExists(jdbc, table) || !columnExists(jdbc, table, scopeCol)
                    || !columnExists(jdbc, table, "repo_id") || !columnExists(jdbc, table, "project_id")) {
                continue;
            }
            String qTable = quoteIdent(table);
            String qScope = quoteIdent(scopeCol);
            for (String repoId : repoIds) {
                String projectId = repoIdToProjectId.get(repoId);
                int n = jdbc.update("UPDATE " + qTable + " SET repo_id = ?, project_id = ? WHERE " + qScope + " = ?",
                        repoId, projectId, repoId);
                total += n;
            }
        }
        return total;
    }

    private static Set<String> virtualTableNames(JdbcTemplate jdbc) {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT name, sql FROM sqlite_master WHERE type = 'table'")) {
                String sql = str(row.get("sql"));
                if (sql != null && sql.toUpperCase(Locale.ROOT).contains("CREATE VIRTUAL TABLE")) {
                    out.add(str(row.get("name")));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean isVirtualTableOrShadow(String table, String sql, Set<String> virtualTables) {
        if (sql != null && sql.toUpperCase(Locale.ROOT).contains("CREATE VIRTUAL TABLE")) {
            return true;
        }
        for (String vt : virtualTables) {
            if (table.startsWith(vt + "_")) {
                return true;
            }
        }
        return false;
    }

    private static void addCandidate(Set<String> out, String raw) {
        if (raw == null) {
            return;
        }
        String s = raw.trim();
        if (s.isEmpty() || "*".equals(s) || s.startsWith("repo_")) {
            return;
        }
        out.add(s);
    }

    private static List<String> parsePathList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String s = raw.trim();
        if (!s.startsWith("[")) {
            return List.of(s);
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            Object parsed = om.readValue(s, Object.class);
            if (parsed instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof String str && !str.isBlank()) {
                        out.add(str);
                    }
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    public static boolean tableExists(JdbcTemplate jdbc, String table) {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type IN ('table','view') AND name = ?",
                    Integer.class, table);
            return n != null && n > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean columnExists(JdbcTemplate jdbc, String table, String column) {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pragma_table_info(?) WHERE name = ?", Integer.class, table, column);
            return n != null && n > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 单元格重写策略：
     * - 待办 item_key（log:/arch:ai:/arch:rule: 前缀）→ 前缀精确映射；
     * - 路径键列（project_path / scope）→ 整值精确映射（支持逗号多路径；裸目录名也映射，不做子串替换）；
     * - 其余文本列 → 仅绝对路径子串替换（不碰同名的项目/仓库名与普通文案）。
     */
    private static String rewriteCell(String table, String col, V8PathRewriter.Rules rules, String value) {
        if ("item_key".equals(col)) {
            return rules.rewriteItemKey(value);
        }
        String scopeCol = PATH_TABLE_COLUMNS.get(table);
        if (scopeCol != null && scopeCol.equals(col)) {
            return rules.rewriteStructuredScope(value);
        }
        return rules.rewrite(value);
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 供 main 检查目标 SQLite 是否为"空"（允许不存在或 0 字节；已有表则拒绝，除非 --overwrite-sqlite）。 */
    public static boolean sqliteHasUserTables(Path path) {
        try {
            if (!Files.exists(path) || Files.size(path) == 0) {
                return false;
            }
        } catch (Exception e) {
            return true;
        }
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
             java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
            return rs.next() && rs.getInt(1) > 0;
        } catch (Exception e) {
            return true;
        }
    }
}
