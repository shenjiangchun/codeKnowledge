package com.huawei.hisi.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.ProjectRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.huawei.hisi.v8.V8Identity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 团队 ↔ 仓库关系服务（2026-12-22，hiapm 多仓聚合项目组建团队方案）：
 * {@code sys_project_repository} 是团队代码范围的权威来源；{@code sys_project} 的三个旧字段保留为
 * 主仓兼容投影（旧版本/旧页面照常工作），主仓变更与旧字段回写在同一事务里。
 *
 * <p>兼容读取：关系表为空且旧 canonical_root 有值时，合成为一条兼容仓库（不写库）——迁移在启动时
 * 已回填，这条兜底只给极端情况。多仓任务没有主仓又没指定仓库时由调用方报 409，不取列表第一项。
 */
@Slf4j
@Service
public class TeamProjectRepositoryService {

    private final JdbcTemplate jdbc;
    private final ProjectRepository projectRepository;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TeamProjectRepositoryService(JdbcTemplate jdbc, ProjectRepository projectRepository,
                                        PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.projectRepository = projectRepository;
        this.transactions = new TransactionTemplate(txManager);
    }

    /** 一条团队-仓库关系。repoId 为 v8 稳定仓库标识（迁移脚本写入或自生成）。 */
    public record Binding(String projectId, String repositoryKey, String repositoryName, String codehubUrl,
                          String canonicalRoot, String gitBranchDefault, boolean primary,
                          String sourceGroupAppId, Long createdAt, Long updatedAt, String repoId) {
    }

    public record SyncOutcome(String projectId, String appId, int added, int updated, int removed, int unchanged,
                              List<String> warnings) {
    }

    /** 规范化路径：绝对路径 + 分隔符统一（Windows 大小写不敏感，小写归一）。 */
    public static String normalizeRoot(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = Path.of(raw.trim()).toAbsolutePath().normalize().toString();
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }
        return normalized;
    }

    /** 稳定仓库键：规范化 canonical_root 的 SHA-256（不依赖展示名）。 */
    public static String repositoryKeyOf(String normalizedRoot) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(normalizedRoot.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 团队的仓库列表；关系表为空时用旧字段合成一条兼容仓库。 */
    public List<Binding> listRepositories(String projectId) {
        List<Binding> rows = jdbc.query("""
                        SELECT project_id, repository_key, repository_name, codehub_url, canonical_root,
                               git_branch_default, is_primary, source_group_app_id, created_at, updated_at, repo_id
                        FROM sys_project_repository WHERE project_id = ? ORDER BY is_primary DESC, id
                        """,
                (rs, n) -> new Binding(rs.getString("project_id"), rs.getString("repository_key"),
                        rs.getString("repository_name"), rs.getString("codehub_url"), rs.getString("canonical_root"),
                        rs.getString("git_branch_default"), rs.getInt("is_primary") != 0,
                        rs.getString("source_group_app_id"), rs.getLong("created_at"), rs.getLong("updated_at"),
                        rs.getString("repo_id")),
                projectId);
        if (!rows.isEmpty()) {
            return rows;
        }
        return projectRepository.findById(projectId)
                .filter(p -> p.canonicalRoot() != null && !p.canonicalRoot().isBlank())
                .map(p -> {
                    String root = normalizeRoot(p.canonicalRoot());
                    return List.of(new Binding(projectId, repositoryKeyOf(root), p.name(), p.codehubUrl(), root,
                            p.gitBranchDefault() == null ? "master" : p.gitBranchDefault(), true, null, null, null,
                            com.huawei.hisi.v8.V8Identity.deterministicRepoIdForPath(root)));
                })
                .orElseGet(List::of);
    }

    /** 团队的代码范围（多仓分析用）：全部仓库路径。 */
    public List<String> resolveProjectPaths(String projectId) {
        return listRepositories(projectId).stream().map(Binding::canonicalRoot).filter(r -> !r.isBlank()).toList();
    }

    /** 主仓路径；无主仓返回 null（调用方按需 409）。 */
    public String resolvePrimaryRoot(String projectId) {
        return listRepositories(projectId).stream().filter(Binding::primary).map(Binding::canonicalRoot)
                .findFirst().orElse(null);
    }

    /** 手工关联一个仓库（校验存在且是 Git 仓库）；primary 由调用方显式传。 */
    public Map<String, Object> bind(String projectId, String name, String rootRaw, String codehubUrl, String branch,
                                    boolean primary) {
        String root = normalizeRoot(rootRaw);
        if (root.isBlank() || !Files.isDirectory(Path.of(root))) {
            return error("路径不存在或不是目录：" + rootRaw);
        }
        if (!Files.isDirectory(Path.of(root).resolve(".git"))) {
            return error("不是 Git 仓库（没有 .git）：" + root);
        }
        String key = repositoryKeyOf(root);
        String repoId = com.huawei.hisi.v8.V8Identity.deterministicRepoIdForPath(root);
        String repoName = name == null || name.isBlank() ? Path.of(root).getFileName().toString() : name;
        String result = transactions.execute(status -> {
            if (primary) {
                jdbc.update("UPDATE sys_project_repository SET is_primary = 0 WHERE project_id = ?", projectId);
            }
            int updated = jdbc.update("""
                    UPDATE sys_project_repository SET repository_name = ?, codehub_url = ?,
                           git_branch_default = ?, repo_id = COALESCE(NULLIF(repo_id, ''), ?),
                           updated_at = strftime('%s','now')
                    WHERE project_id = ? AND repository_key = ?
                    """, repoName, codehubUrl, branch == null ? "master" : branch, repoId, projectId, key);
            if (updated == 0) {
                jdbc.update("""
                        INSERT INTO sys_project_repository
                            (project_id, repository_key, repository_name, codehub_url, canonical_root,
                             git_branch_default, is_primary, repo_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, projectId, key, repoName, codehubUrl, root, branch == null ? "master" : branch,
                        primary ? 1 : 0, repoId);
            } else if (primary) {
                jdbc.update("UPDATE sys_project_repository SET is_primary = 1 WHERE project_id = ? AND repository_key = ?",
                        projectId, key);
            }
            return null;
        });
        if (primary) {
            syncLegacyFields(projectId, root, codehubUrl, branch == null ? "master" : branch);
        }
        syncIdentityRegistry();
        log.info("[TeamRepo] 关联仓库 project={} root={} primary={} repoId={}", projectId, root, primary, repoId);
        return Map.of("success", true, "repositoryKey", key, "repoId", repoId);
    }

    /**
     * v8：不需要目录校验的仓库行补齐（项目创建/旧单仓字段修改时调用）：已存在同 key 跳过。
     * 返回生成的 repoId；路径为空返回 null。
     */
    public String ensureRepositoryRow(String projectId, String name, String rootRaw, String codehubUrl,
                                      String branch, boolean primary) {
        if (rootRaw == null || rootRaw.isBlank()) {
            return null;
        }
        String root = normalizeRoot(rootRaw);
        if (root.isBlank()) {
            return null;
        }
        String key = repositoryKeyOf(root);
        String repoId = com.huawei.hisi.v8.V8Identity.deterministicRepoIdForPath(root);
        String repoName = name == null || name.isBlank() ? root : name;
        if (primary) {
            jdbc.update("UPDATE sys_project_repository SET is_primary = 0 WHERE project_id = ?", projectId);
        }
        int updated = jdbc.update("""
                UPDATE sys_project_repository SET repository_name = ?, codehub_url = ?,
                       git_branch_default = ?, repo_id = COALESCE(NULLIF(repo_id, ''), ?),
                       updated_at = strftime('%s','now')
                WHERE project_id = ? AND repository_key = ?
                """, repoName, codehubUrl, branch == null ? "master" : branch, repoId, projectId, key);
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO sys_project_repository
                        (project_id, repository_key, repository_name, codehub_url, canonical_root,
                         git_branch_default, is_primary, repo_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, projectId, key, repoName, codehubUrl, root, branch == null ? "master" : branch,
                    primary ? 1 : 0, repoId);
        } else if (primary) {
            jdbc.update("UPDATE sys_project_repository SET is_primary = 1 WHERE project_id = ? AND repository_key = ?",
                    projectId, key);
        }
        syncIdentityRegistry();
        return repoId;
    }

    /**
     * 旧单仓字段（PUT /api/team/projects/{id} 的 canonicalRoot）变化后同步仓库行：
     * 无仓库行 → 补一行；仅一行 → 替换为该路径；多仓项目的字段变更已由控制器 409 拦截。
     */
    public void applyLegacyRootChange(String projectId, String name, String rootRaw, String codehubUrl, String branch) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_project_repository WHERE project_id = ?", Integer.class, projectId);
        if (count == null || count == 0) {
            ensureRepositoryRow(projectId, name, rootRaw, codehubUrl, branch, true);
            return;
        }
        if (count == 1) {
            jdbc.update("DELETE FROM sys_project_repository WHERE project_id = ?", projectId);
            ensureRepositoryRow(projectId, name, rootRaw, codehubUrl, branch, true);
        }
    }

    /** 项目删除/改名等操作后刷新 v8 身份注册表。 */
    public void refreshIdentityRegistry() {
        syncIdentityRegistry();
    }

    private void syncIdentityRegistry() {
        try {
            com.huawei.hisi.v8.V8Identity.ensureIdentityRows(jdbc);
            com.huawei.hisi.v8.V8Identity.loadFrom(jdbc, "teamRepo");
        } catch (Exception e) {
            log.debug("[TeamRepo] v8 身份注册表刷新跳过: {}", e.getMessage());
        }
    }

    /** 解除关联（不删本地仓库）。主仓必须先另设或明确允许无主仓。 */
    public Map<String, Object> unbind(String projectId, String repositoryKey, boolean allowNoPrimary) {
        List<Binding> rows = listRepositories(projectId);
        Binding target = rows.stream().filter(b -> b.repositoryKey().equals(repositoryKey)).findFirst().orElse(null);
        if (target == null) {
            return error("没有这个仓库：" + repositoryKey);
        }
        if (target.primary() && !allowNoPrimary) {
            return error("这是主仓库：请先把另一个仓库设为主仓（或显式允许团队进入无主仓状态）再解除。");
        }
        transactions.executeWithoutResult(status ->
                jdbc.update("DELETE FROM sys_project_repository WHERE project_id = ? AND repository_key = ?",
                        projectId, repositoryKey));
        syncIdentityRegistry();
        log.info("[TeamRepo] 解除关联 project={} root={}", projectId, target.canonicalRoot());
        return Map.of("success", true);
    }

    /** 设主仓：同项目仅一条主仓，旧字段在同一事务里回写。 */
    public Map<String, Object> setPrimary(String projectId, String repositoryKey) {
        Binding target = listRepositories(projectId).stream()
                .filter(b -> b.repositoryKey().equals(repositoryKey)).findFirst().orElse(null);
        if (target == null) {
            return error("没有这个仓库：" + repositoryKey);
        }
        transactions.executeWithoutResult(status -> {
            jdbc.update("UPDATE sys_project_repository SET is_primary = 0 WHERE project_id = ?", projectId);
            jdbc.update("UPDATE sys_project_repository SET is_primary = 1 WHERE project_id = ? AND repository_key = ?",
                    projectId, repositoryKey);
            syncLegacyFields(projectId, target.canonicalRoot(), target.codehubUrl(), target.gitBranchDefault());
        });
        syncIdentityRegistry();
        return Map.of("success", true);
    }

    /** 从聚合项目幂等同步仓库集合（MERGE 默认只增改不删；removeMissing=true 才解除来源已消失的绑定）。 */
    public SyncOutcome syncFromGroup(String projectId, String appId, boolean removeMissing) {
        Map<String, Object> group = findGroup(appId);
        if (group == null) {
            throw new IllegalArgumentException("聚合项目不存在：" + appId);
        }
        List<String> groupPaths = parsePaths(String.valueOf(group.get("project_paths")));
        int added = 0, updated = 0, removed = 0, unchanged = 0;
        List<String> warnings = new ArrayList<>();
        Map<String, String> newRoots = new LinkedHashMap<>();
        for (String raw : groupPaths) {
            String root = normalizeRoot(raw);
            if (root.isBlank()) {
                warnings.add("路径为空，跳过：" + raw);
                continue;
            }
            if (!Files.isDirectory(Path.of(root))) {
                warnings.add("路径不存在，跳过：" + root);
                continue;
            }
            String key = repositoryKeyOf(root);
            if (newRoots.containsKey(key)) {
                warnings.add("重复路径已合并：" + root);
                continue;
            }
            newRoots.put(key, root);
        }
        Integer[] counters = transactions.execute(status -> {
            int a = 0, u = 0, r = 0, c = 0;
            Map<String, Object>[] remote = new Map[]{null};
            for (Map.Entry<String, String> e : newRoots.entrySet()) {
                Map<String, Object> info = remoteInfo(e.getValue());
                String name = info.getOrDefault("name", Path.of(e.getValue()).getFileName().toString()).toString();
                String url = (String) info.get("url");
                String branch = (String) info.getOrDefault("branch", "master");
                Integer exists = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM sys_project_repository WHERE project_id = ? AND repository_key = ?",
                        Integer.class, projectId, e.getKey());
                if (exists != null && exists > 0) {
                    int up = jdbc.update("""
                            UPDATE sys_project_repository SET repository_name = ?, codehub_url = ?,
                                   git_branch_default = ?, source_group_app_id = ?, updated_at = strftime('%s','now')
                            WHERE project_id = ? AND repository_key = ?
                            """, name, url, branch, appId, projectId, e.getKey());
                    if (up > 0) {
                        u++;
                    } else {
                        c++;
                    }
                } else {
                    String newRepoId = com.huawei.hisi.v8.V8Identity.deterministicRepoIdForPath(e.getValue());
                    jdbc.update("""
                            INSERT INTO sys_project_repository
                                (project_id, repository_key, repository_name, codehub_url, canonical_root,
                                 git_branch_default, is_primary, source_group_app_id, repo_id)
                            VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
                            """, projectId, e.getKey(), name, url, e.getValue(), branch, appId, newRepoId);
                    a++;
                }
            }
            if (removeMissing) {
                r = jdbc.update("""
                        DELETE FROM sys_project_repository
                        WHERE project_id = ? AND source_group_app_id = ?
                          AND repository_key NOT IN (%s)
                        """.formatted(String.join(",", java.util.Collections.nCopies(newRoots.size(), "?"))),
                        prepend(projectId, appId, newRoots.keySet()));
            }
            return new Integer[]{a, u, r, c};
        });
        if (counters != null) {
            added = counters[0];
            updated = counters[1];
            removed = counters[2];
            unchanged = counters[3];
        }
        log.info("[TeamRepo] 聚合同步 project={} appId={} added={} updated={} removed={} unchanged={} warnings={}",
                projectId, appId, added, updated, removed, unchanged, warnings.size());
        syncIdentityRegistry();
        return new SyncOutcome(projectId, appId, added, updated, removed, unchanged, warnings);
    }

    /** 项目有多个仓库且没有主仓 → 任务侧应 409（不取列表第一项）。 */
    public boolean requiresExplicitRepository(String projectId) {
        List<Binding> rows = listRepositories(projectId);
        return rows.size() > 1 && rows.stream().noneMatch(Binding::primary);
    }

    // ── 内部 ──

    private void syncLegacyFields(String projectId, String root, String codehubUrl, String branch) {
        jdbc.update("""
                UPDATE sys_project SET canonical_root = ?, codehub_url = ?, git_branch_default = ?, updated_at = strftime('%s','now')
                WHERE id = ?
                """, root, codehubUrl, branch == null ? "master" : branch, projectId);
    }

    private Map<String, Object> findGroup(String appId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT app_id, app_name, project_paths FROM project_group WHERE app_id = ?", appId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<String> parsePaths(String json) {
        try {
            if (json == null || json.isBlank()) {
                return List.of();
            }
            Object parsed = objectMapper.readValue(json, Object.class);
            if (parsed instanceof List<?> list) {
                return list.stream().map(String::valueOf).toList();
            }
            return List.of(String.valueOf(parsed));
        } catch (Exception e) {
            log.warn("[TeamRepo] 聚合项目路径 JSON 解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 用 remote_project 补齐名称/远端/分支：优先 local_path 匹配，其次 git_url 尾段与路径名匹配。 */
    private Map<String, Object> remoteInfo(String root) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, git_url, branch, local_path FROM remote_project WHERE clone_status IN ('CLONED','DONE')");
        String lowerRoot = root.toLowerCase(Locale.ROOT);
        for (Map<String, Object> r : rows) {
            String local = r.get("local_path") == null ? "" : normalizeRoot(String.valueOf(r.get("local_path")));
            if (!local.isEmpty() && local.equals(lowerRoot)) {
                return Map.of("name", r.get("name") == null ? "" : r.get("name"),
                        "url", r.get("git_url") == null ? "" : r.get("git_url"),
                        "branch", r.get("branch") == null ? "master" : r.get("branch"));
            }
        }
        String base = Path.of(root).getFileName().toString().toLowerCase(Locale.ROOT);
        for (Map<String, Object> r : rows) {
            String url = String.valueOf(r.get("git_url") == null ? "" : r.get("git_url")).toLowerCase(Locale.ROOT);
            if (!url.isEmpty() && (url.endsWith(base + ".git") || url.endsWith("/" + base))) {
                return Map.of("name", r.get("name") == null ? base : r.get("name"),
                        "url", r.get("git_url") == null ? "" : r.get("git_url"),
                        "branch", r.get("branch") == null ? "master" : r.get("branch"));
            }
        }
        return Map.of("name", base, "url", "", "branch", "master");
    }

    private static Object[] prepend(String projectId, String appId, java.util.Set<String> keys) {
        Object[] out = new Object[keys.size() + 2];
        out[0] = projectId;
        out[1] = appId;
        int i = 2;
        for (String k : keys) {
            out[i++] = k;
        }
        return out;
    }

    private static Map<String, Object> error(String message) {
        return Map.of("success", false, "error", message);
    }
}
