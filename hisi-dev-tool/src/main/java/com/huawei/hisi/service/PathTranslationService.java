package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.GraphFileLookup;
import com.huawei.hisi.repository.GraphPathCatalog;
import com.huawei.hisi.utils.PathUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 路径翻译层（v6.0 team-platform 2.1，design §4.2）。
 *
 * <p>入向：{@code (projectId, 仓库相对路径)} → 校验调用者对该项目可及 → 归一化（拒绝 {@code ..} 与绝对路径、
 * 压缩斜杠、反斜杠归一）→ 大小写折叠到图谱已收录的规范路径 → 拼 {@code canonical_root} → 查图谱。
 * 出向：规范路径 → 仓库相对路径（见 {@link #toRelative}）。图谱内部按规范路径存的键不动。</p>
 *
 * <p>规范绝对路径只在服务端内部使用，不出 API：对外一律回仓库相对路径。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PathTranslationService {

    public static final String STATUS_INDEXED = "INDEXED";
    public static final String STATUS_NOT_INDEXED = "NOT_INDEXED";
    public static final String NOT_INDEXED_MESSAGE = "图谱未收录该路径";
    /** 单次批量翻译的路径数上限。 */
    public static final int MAX_BATCH = 100;

    /** 翻译结果：relativePath 为仓库相对形式（真实大小写以图谱为准）。 */
    public record Translated(String relativePath, String canonicalPath, boolean indexed) {
    }

    /** 对外的一条翻译结果（不带规范绝对路径）。 */
    public record Resolution(String input, String relativePath, boolean indexed) {
    }

    /** 批量翻译结果：同一文件的多种写法在 distinctPaths 里只出现一次。 */
    public record BulkResolution(String projectId, List<Resolution> resolutions, List<String> distinctPaths) {
    }

    /** 图谱节点；路径已回译为仓库相对形式。 */
    public record GraphNode(String label, String name, String relativePath, Integer startLine, Integer endLine) {
    }

    /** 相对路径查图谱的结果；found=false 即「未收录」。 */
    public record Lookup(String projectId, String relativePath, boolean found, String status, String message,
                         List<GraphNode> nodes) {
    }

    private final ProjectAccessService accessService;
    private final GraphPathCatalog catalog;
    private final GraphFileLookup fileLookup;

    /** 批量入向翻译。先校验完全部路径再碰图谱：有非法路径时整个请求拒绝，不落到图查询。 */
    public BulkResolution resolve(ProjectAccessService.Caller caller, String projectId, List<String> inputs) {
        Project project = requireProject(caller, projectId);
        if (inputs == null || inputs.isEmpty()) {
            throw new PathTranslationException(400, "path 不能为空");
        }
        if (inputs.size() > MAX_BATCH) {
            throw new PathTranslationException(400, "单次最多翻译 " + MAX_BATCH + " 个路径");
        }
        List<Translated> translated = translate(project, inputs);
        List<Resolution> resolutions = new ArrayList<>(inputs.size());
        Set<String> distinct = new LinkedHashSet<>();
        for (int i = 0; i < inputs.size(); i++) {
            Translated t = translated.get(i);
            resolutions.add(new Resolution(inputs.get(i), t.relativePath(), t.indexed()));
            distinct.add(t.relativePath());
        }
        return new BulkResolution(projectId, List.copyOf(resolutions), List.copyOf(distinct));
    }

    /** 以仓库相对路径查图谱：翻译成规范路径执行查询，结果里的路径回译为仓库相对形式；图谱没有 → 未收录。 */
    public Lookup lookupFile(ProjectAccessService.Caller caller, String projectId, String input) {
        Project project = requireProject(caller, projectId);
        String root = canonicalRoot(project);
        Translated t = translate(project, List.of(input)).get(0);
        if (!t.indexed()) {
            return notIndexed(projectId, t);
        }
        List<GraphNode> nodes = new ArrayList<>();
        for (Map<String, Object> row : fileLookup.nodesInFile(root, t.canonicalPath())) {
            String relative = toRelative(root, String.valueOf(row.get("filePath")));
            String name = row.get("name") == null || String.valueOf(row.get("name")).isBlank()
                    ? relative : String.valueOf(row.get("name"));
            nodes.add(new GraphNode((String) row.get("label"), name, relative,
                    intValue(row.get("startLine")), intValue(row.get("endLine"))));
        }
        // 目录快照说已收录、但此刻查不到节点（图谱刚变更且快照未失效）：按未收录返回，不猜测
        if (nodes.isEmpty()) {
            return notIndexed(projectId, t);
        }
        return new Lookup(projectId, t.relativePath(), true, STATUS_INDEXED, null, List.copyOf(nodes));
    }

    /** 出向：规范路径 → 仓库相对路径；不在该项目根下的原样返回。 */
    public String toRelative(String canonicalRoot, String canonicalPath) {
        String prefix = canonicalRoot + "/";
        return canonicalPath.startsWith(prefix) ? canonicalPath.substring(prefix.length()) : canonicalPath;
    }

    private List<Translated> translate(Project project, List<String> inputs) {
        String root = canonicalRoot(project);
        List<String> relatives = new ArrayList<>(inputs.size());
        for (String input : inputs) {
            // spec：路径含 .. / 绝对路径 → 拒绝该请求（归一化器本身对 .. 是剥离，这里在入口先拒）
            if (RepoPathNormalizer.isAbsolute(input)) {
                throw RepoPathNormalizer.reject(RepoPathNormalizer.Reject.ABSOLUTE, input);
            }
            if (RepoPathNormalizer.hasParentSegment(input)) {
                throw RepoPathNormalizer.reject(RepoPathNormalizer.Reject.PARENT_SEGMENT, input);
            }
            relatives.add(RepoPathNormalizer.normalize(input));
        }
        GraphPathCatalog.Snapshot snapshot = catalog.get(root);
        List<Translated> out = new ArrayList<>(inputs.size());
        for (String relative : relatives) {
            String canonical = root + "/" + relative;
            boolean indexed = snapshot.contains(canonical);
            String actual = indexed ? snapshot.actualPath(canonical) : canonical;
            out.add(new Translated(indexed ? toRelative(root, actual) : relative, actual, indexed));
        }
        return out;
    }

    private Project requireProject(ProjectAccessService.Caller caller, String projectId) {
        ProjectAccessService.Grant grant = accessService.authorizeRead(caller, projectId);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            throw new PathTranslationException(404, "项目不存在");
        }
        if (!grant.isOk()) {
            throw new PathTranslationException(403, "不是该项目成员，无权访问");
        }
        return grant.project();
    }

    private static String canonicalRoot(Project project) {
        String root = PathUtils.normalize(project.canonicalRoot());
        if (root.isEmpty()) {
            throw new PathTranslationException(409, "项目未登记 canonical_root，无法翻译路径");
        }
        return root;
    }

    /** Neo4j 的整数属性回来是 Long，统一成 Integer 出 JSON。 */
    private static Integer intValue(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static Lookup notIndexed(String projectId, Translated t) {
        return new Lookup(projectId, t.relativePath(), false, STATUS_NOT_INDEXED, NOT_INDEXED_MESSAGE, List.of());
    }
}
