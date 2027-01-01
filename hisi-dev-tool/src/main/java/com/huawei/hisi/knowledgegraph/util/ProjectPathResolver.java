package com.huawei.hisi.knowledgegraph.util;

import com.huawei.hisi.utils.PathUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public final class ProjectPathResolver {

    private ProjectPathResolver() {}

    /**
     * Merge single projectPath + optional projectPaths list into a deduplicated scope list.
     * Priority: projectPaths list > single projectPath > empty.
     *
     * <p>v8：每个 token 可以是物理路径、repo_id（{@code repo_xxx}）、project_id、
     * project_key 或 {@code repo:<id>} / {@code project:<key>}；id 模式下统一归一化为 repo_id 作用域键，
     * path 模式（未迁移旧库）保持物理路径。未知词按规范化路径透传（兼容单测临时目录）。
     */
    public static List<String> resolve(String projectPath, List<String> projectPaths) {
        if (projectPaths != null && !projectPaths.isEmpty()) {
            return com.huawei.hisi.v8.V8Identity.resolveTokens(projectPaths);
        }
        if (projectPath != null && !projectPath.isBlank()) {
            return com.huawei.hisi.v8.V8Identity.resolveTokens(List.of(projectPath));
        }
        return new ArrayList<>();
    }

    /** v8 通用多仓入参：projectPath/projectPaths/projectId/projectIds/repoId/repoIds 合并去重解析。 */
    public static List<String> resolve(String projectPath, List<String> projectPaths,
                                       String projectId, List<String> projectIds,
                                       String repoId, List<String> repoIds) {
        return com.huawei.hisi.v8.V8Identity.resolveScopes(
                projectPath, projectPaths, projectId, projectIds, repoId, repoIds);
    }

    /** 单仓语义接口：多仓库展开时抛 IllegalArgumentException（由全局异常处理转 400）。 */
    public static String resolveSingle(String projectPath, List<String> projectPaths) {
        List<String> raw = new ArrayList<>();
        if (projectPaths != null && !projectPaths.isEmpty()) {
            raw.addAll(projectPaths);
        } else if (projectPath != null && !projectPath.isBlank()) {
            raw.add(projectPath);
        }
        return com.huawei.hisi.v8.V8Identity.resolveSingleScopeList(raw);
    }

    public static String resolveSingle(Collection<String> tokens) {
        return com.huawei.hisi.v8.V8Identity.resolveSingleScopeList(tokens);
    }

    /**
     * 统一委托 PathUtils.normalize —— 反斜杠→正斜杠、trim、去末尾斜杠。
     */
    public static String normalize(String path) {
        return PathUtils.normalize(path);
    }

    /** 作用域键 → 物理目录（id 模式 repo_id 映射回 canonical_root；path 模式原样规范化）。 */
    public static String fsPath(String scopeOrPath) {
        return com.huawei.hisi.v8.V8Identity.fsPath(scopeOrPath);
    }

    /**
     * 把输入路径扩成图谱口径的全路径：{@code remote_project.local_path} 存的是裸名
     * （如 {@code activity-management-service}），而 Neo4j 里的 projectPath 是 clone 全路径
     * （{@code D:/…/remote-repos/activity-management-service}）。脚本/agent 直接拿裸名来查诊断，
     * 会整份报告查空。
     *
     * <p>匹配顺序：与全路径逐字相等 → 与裸名逐字相等 → 以「/裸名」结尾（相对/半路径）。
     * 都匹配不上原样归一返回（本地项目路径本来就该是全路径）。
     */
    public static List<String> expandToFullPaths(List<String> paths,
                                                 Map<String, String> fullPathByLocal,
                                                 java.util.Set<String> fullPaths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String p : paths) {
            out.add(expandOne(p, fullPathByLocal, fullPaths));
        }
        return new ArrayList<>(out);
    }

    static String expandOne(String path, Map<String, String> fullPathByLocal, java.util.Set<String> fullPaths) {
        String n = normalize(path);
        if (n.isEmpty() || fullPaths.contains(n)) {
            return n;
        }
        String byLocal = fullPathByLocal.get(n);
        if (byLocal != null) {
            return byLocal;
        }
        for (Map.Entry<String, String> e : fullPathByLocal.entrySet()) {
            if (n.endsWith("/" + e.getKey())) {
                return e.getValue();
            }
        }
        return n;
    }
}
