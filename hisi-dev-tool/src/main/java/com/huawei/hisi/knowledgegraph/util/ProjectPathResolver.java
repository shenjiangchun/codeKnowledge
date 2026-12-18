package com.huawei.hisi.knowledgegraph.util;

import com.huawei.hisi.utils.PathUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public final class ProjectPathResolver {

    private ProjectPathResolver() {}

    /**
     * Merge single projectPath + optional projectPaths list into a deduplicated, normalized list.
     * Priority: projectPaths list > single projectPath > empty.
     */
    public static List<String> resolve(String projectPath, List<String> projectPaths) {
        LinkedHashSet<String> result = new LinkedHashSet<>();

        if (projectPaths != null && !projectPaths.isEmpty()) {
            for (String p : projectPaths) {
                if (p != null && !p.isBlank()) {
                    result.add(normalize(p));
                }
            }
        }

        if (result.isEmpty() && projectPath != null && !projectPath.isBlank()) {
            result.add(normalize(projectPath));
        }

        return new ArrayList<>(result);
    }

    /**
     * 统一委托 PathUtils.normalize —— 反斜杠→正斜杠、trim、去末尾斜杠。
     */
    public static String normalize(String path) {
        return PathUtils.normalize(path);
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
