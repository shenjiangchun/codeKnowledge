package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.GraphFileLookup;
import com.huawei.hisi.repository.GraphPathCatalog;
import com.huawei.hisi.service.PathTranslationService.BulkResolution;
import com.huawei.hisi.service.PathTranslationService.Lookup;
import com.huawei.hisi.service.ProjectAccessService.Caller;
import com.huawei.hisi.service.ProjectAccessService.Decision;
import com.huawei.hisi.service.ProjectAccessService.Grant;
import com.huawei.hisi.service.RepoPathNormalizer.InvalidRepoPathException;
import com.huawei.hisi.service.RepoPathNormalizer.Reject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * v6.0 2.1 路径翻译层：design §4.2 边界用例清单，每条一个测试。
 * 第 1–8 个方法与清单一一对应，顺序同 design。
 */
@ExtendWith(MockitoExtension.class)
class PathTranslationServiceTest {

    private static final String PROJECT_ID = "p1";
    /** canonical_root 在注册表里是反斜杠 + 末尾斜杠的写法，翻译前先归一。 */
    private static final Project PROJECT = new Project(PROJECT_ID, "demo", null, "D:\\proj\\demo\\", "master", "root", 1L, 2L, "PRIVATE");
    private static final String ROOT = "D:/proj/demo";
    private static final String FOO = ROOT + "/src/main/java/com/x/Foo.java";
    private static final Caller ADMIN = new Caller("root", true);
    private static final Caller MEMBER = new Caller("alice", false);

    @Mock
    private ProjectAccessService accessService;
    @Mock
    private GraphPathCatalog catalog;
    @Mock
    private GraphFileLookup fileLookup;

    @InjectMocks
    private PathTranslationService service;

    private void readable(Caller caller, Project project) {
        when(accessService.authorizeRead(caller, PROJECT_ID)).thenReturn(new Grant(Decision.OK, project));
    }

    private void graphKnows(String... canonicalPaths) {
        when(catalog.get(ROOT)).thenReturn(GraphPathCatalog.Snapshot.of(List.of(canonicalPaths)));
    }

    private static Map<String, Object> row(String label, String name, Long startLine, Long endLine, String filePath) {
        Map<String, Object> row = new HashMap<>();
        row.put("label", label);
        row.put("name", name);
        row.put("startLine", startLine);
        row.put("endLine", endLine);
        row.put("filePath", filePath);
        return row;
    }

    private void fooNode() {
        when(fileLookup.nodesInFile(ROOT, FOO)).thenReturn(List.of(
                row("Class", "com.x.Foo", 3L, 40L, FOO)));
    }

    // ── 1. `..` / 绝对路径注入 ──────────────────────────────────────────

    /** 清单 1：.. / 绝对路径注入——拒绝该请求，不落到图查询。 */
    @Test
    void injectionWithParentOrAbsolutePathIsRejectedBeforeAnyGraphQuery() {
        readable(ADMIN, PROJECT);
        Map<String, Reject> attacks = new LinkedHashMap<>();
        attacks.put("../etc/passwd", Reject.PARENT_SEGMENT);
        attacks.put("src/../../pom.xml", Reject.PARENT_SEGMENT);
        attacks.put("..\\..\\windows\\system32", Reject.PARENT_SEGMENT);
        attacks.put("..", Reject.PARENT_SEGMENT);
        attacks.put("/etc/passwd", Reject.ABSOLUTE);
        attacks.put("C:/Windows/win.ini", Reject.ABSOLUTE);
        attacks.put("c:\\Windows\\win.ini", Reject.ABSOLUTE);
        attacks.put("C:win.ini", Reject.ABSOLUTE);
        attacks.put("\\\\server\\share\\x", Reject.ABSOLUTE);

        attacks.forEach((bad, reason) -> {
            InvalidRepoPathException single = assertThrows(InvalidRepoPathException.class,
                    () -> service.lookupFile(ADMIN, PROJECT_ID, bad), bad);
            assertEquals(400, single.code(), bad);
            assertEquals(reason, single.reason(), bad);

            // 批量里混进一条非法路径：整个请求拒绝，合法的那几条也不查
            PathTranslationException batch = assertThrows(PathTranslationException.class,
                    () -> service.resolve(ADMIN, PROJECT_ID, List.of("pom.xml", bad)), bad);
            assertEquals(400, batch.code(), bad);
        });
        verifyNoInteractions(catalog, fileLookup);
    }

    // ── 2. 中文与空格编码 ────────────────────────────────────────────────

    /** 清单 2：中文与空格编码——HTTP 层解码一次后原样保留，不再二次解码。 */
    @Test
    void chineseAndSpaceSurviveTranslation() {
        readable(MEMBER, PROJECT);
        String cjk = ROOT + "/src/main/java/服务/订单 服务.java";
        graphKnows(cjk);
        when(fileLookup.nodesInFile(ROOT, cjk)).thenReturn(List.of(
                row("Class", "com.x.服务.订单 服务", 1L, 30L, cjk)));

        Lookup lookup = service.lookupFile(MEMBER, PROJECT_ID, "src/main/java/服务/订单 服务.java");

        assertTrue(lookup.found());
        assertEquals("src/main/java/服务/订单 服务.java", lookup.relativePath());
        assertEquals("src/main/java/服务/订单 服务.java", lookup.nodes().get(0).relativePath());
        assertEquals("com.x.服务.订单 服务", lookup.nodes().get(0).name());
        verify(fileLookup).nodesInFile(ROOT, ROOT + "/src/main/java/服务/订单 服务.java");

        // 文件名里字面的 %20 / %2F 不是编码，不能被再解一次
        BulkResolution literal = service.resolve(MEMBER, PROJECT_ID, List.of("doc/a%20b%2Fc.md"));
        assertEquals("doc/a%20b%2Fc.md", literal.resolutions().get(0).relativePath());
        assertFalse(literal.resolutions().get(0).indexed());
    }

    // ── 3. 大小写（Windows 不敏感 vs 服务器） ───────────────────────────

    /** 清单 3：大小写变体折叠到图谱已收录的路径，只产生一个键。 */
    @Test
    void caseVariantsFoldToTheIndexedPath() {
        readable(MEMBER, PROJECT);
        graphKnows(FOO);
        fooNode();

        for (String variant : List.of("SRC/main/JAVA/com/x/FOO.java", "src/main/java/com/x/foo.Java")) {
            Lookup lookup = service.lookupFile(MEMBER, PROJECT_ID, variant);
            assertTrue(lookup.found(), variant);
            assertEquals("src/main/java/com/x/Foo.java", lookup.relativePath(), variant);
        }
        // 两次查图谱用的是同一个规范路径（同一文件不产生两个键）
        verify(fileLookup, times(2)).nodesInFile(ROOT, FOO);
        verify(catalog, times(2)).get(ROOT);

        // 图谱里没有的文件：大小写无从折叠，按送来的写法原样返回并判未收录
        assertFalse(service.lookupFile(MEMBER, PROJECT_ID, "SRC/Nope.JAVA").found());
    }

    // ── 4. 斜杠混用 ────────────────────────────────────────────────────

    /** 清单 4：斜杠混用 / 重复斜杠 / ./ / 末尾斜杠 → 同一条相对路径。 */
    @Test
    void mixedAndDuplicatedSlashesResolveToSamePath() {
        readable(ADMIN, PROJECT);
        graphKnows(FOO);

        BulkResolution result = service.resolve(ADMIN, PROJECT_ID, List.of(
                "src\\main\\java\\com\\x\\Foo.java",
                "src//main/./java/com/x/Foo.java",
                "./src/main/java/com/x/Foo.java/",
                "src/main/java/com/x/Foo.java"));

        assertEquals(List.of("src/main/java/com/x/Foo.java", "src/main/java/com/x/Foo.java",
                "src/main/java/com/x/Foo.java", "src/main/java/com/x/Foo.java"),
                result.resolutions().stream().map(PathTranslationService.Resolution::relativePath).toList());
        assertTrue(result.resolutions().stream().allMatch(PathTranslationService.Resolution::indexed));
        assertEquals(List.of("src/main/java/com/x/Foo.java"), result.distinctPaths());
    }

    // ── 5. 不存在的 projectId ───────────────────────────────────────────

    /** 清单 5：不存在的 projectId——404，不落到图查询。 */
    @Test
    void unknownProjectIsRejectedBeforeAnyGraphQuery() {
        when(accessService.authorizeRead(MEMBER, PROJECT_ID)).thenReturn(Grant.of(Decision.PROJECT_NOT_FOUND));

        PathTranslationException lookup = assertThrows(PathTranslationException.class,
                () -> service.lookupFile(MEMBER, PROJECT_ID, "pom.xml"));
        PathTranslationException resolve = assertThrows(PathTranslationException.class,
                () -> service.resolve(MEMBER, PROJECT_ID, List.of("pom.xml")));

        assertEquals(404, lookup.code());
        assertEquals("项目不存在", lookup.getMessage());
        assertEquals(404, resolve.code());
        verifyNoInteractions(catalog, fileLookup);
    }

    // ── 6. 成员不可及 projectId ─────────────────────────────────────────

    /** 清单 6：成员不可及的 projectId——403，不落到图查询。 */
    @Test
    void nonMemberIsRejectedBeforeAnyGraphQuery() {
        when(accessService.authorizeRead(MEMBER, PROJECT_ID)).thenReturn(Grant.of(Decision.FORBIDDEN));

        PathTranslationException lookup = assertThrows(PathTranslationException.class,
                () -> service.lookupFile(MEMBER, PROJECT_ID, "src/main/java/com/x/Foo.java"));
        PathTranslationException resolve = assertThrows(PathTranslationException.class,
                () -> service.resolve(MEMBER, PROJECT_ID, List.of("src/main/java/com/x/Foo.java")));

        assertEquals(403, lookup.code());
        assertEquals("不是该项目成员，无权访问", lookup.getMessage());
        assertEquals(403, resolve.code());
        verifyNoInteractions(catalog, fileLookup);
    }

    // ── 7. 图谱缺失路径返回「未收录」 ───────────────────────────────────

    /** 清单 7：图谱缺失路径——返回「未收录」，不猜测、不报错。 */
    @Test
    void pathMissingFromGraphReturnsNotIndexed() {
        readable(MEMBER, PROJECT);
        graphKnows(FOO);

        Lookup missing = service.lookupFile(MEMBER, PROJECT_ID, "README.md");

        assertFalse(missing.found());
        assertEquals(PathTranslationService.STATUS_NOT_INDEXED, missing.status());
        assertEquals(PathTranslationService.NOT_INDEXED_MESSAGE, missing.message());
        assertEquals("README.md", missing.relativePath());
        assertTrue(missing.nodes().isEmpty());
        verifyNoInteractions(fileLookup);

        // 该项目还没建图（目录为空）：同样是未收录
        when(catalog.get(ROOT)).thenReturn(GraphPathCatalog.Snapshot.of(List.of()));
        Lookup noGraph = service.lookupFile(MEMBER, PROJECT_ID, "src/main/java/com/x/Foo.java");
        assertFalse(noGraph.found());
        assertEquals(PathTranslationService.STATUS_NOT_INDEXED, noGraph.status());
        verifyNoInteractions(fileLookup);
    }

    // ── 8. 同一文件两种写法去重 ─────────────────────────────────────────

    /** 清单 8：同一文件两种写法去重。 */
    @Test
    void twoSpellingsOfOneFileDedupeToOnePath() {
        readable(MEMBER, PROJECT);
        graphKnows(FOO);

        BulkResolution result = service.resolve(MEMBER, PROJECT_ID, List.of(
                "src/main/java/com/x/Foo.java",
                "src\\main\\java\\com\\X\\foo.JAVA"));

        assertEquals(2, result.resolutions().size(), "逐条回执保留，调用方能对回自己的输入");
        assertEquals(List.of("src/main/java/com/x/Foo.java"), result.distinctPaths());
    }

    // ── 清单之外：回译与兜底 ────────────────────────────────────────────

    @Test
    void lookupTranslatesNodePathsBackToRepoRelative() {
        readable(MEMBER, PROJECT);
        graphKnows(FOO);
        when(fileLookup.nodesInFile(ROOT, FOO)).thenReturn(List.of(
                row("Class", "com.x.Foo", 3L, 40L, FOO),
                row("Method", "com.x.Foo.bar", 10L, 12L, FOO),
                row("ChurnNode", null, null, null, FOO)));

        Lookup lookup = service.lookupFile(MEMBER, PROJECT_ID, "src/main/java/com/x/Foo.java");

        assertTrue(lookup.found());
        assertEquals(PathTranslationService.STATUS_INDEXED, lookup.status());
        assertNull(lookup.message());
        assertEquals(3, lookup.nodes().size());
        assertEquals("src/main/java/com/x/Foo.java", lookup.nodes().get(1).relativePath());
        assertEquals("com.x.Foo.bar", lookup.nodes().get(1).name());
        assertEquals(Integer.valueOf(10), lookup.nodes().get(1).startLine());
        assertEquals(Integer.valueOf(12), lookup.nodes().get(1).endLine());
        // 没有名字的节点（如 ChurnNode）用相对路径当名字，不出绝对路径
        assertEquals("src/main/java/com/x/Foo.java", lookup.nodes().get(2).name());
        assertNull(lookup.nodes().get(2).startLine());
    }

    @Test
    void lookupFallsBackToNotIndexedWhenSnapshotIsStale() {
        readable(MEMBER, PROJECT);
        graphKnows(FOO);
        when(fileLookup.nodesInFile(ROOT, FOO)).thenReturn(new ArrayList<>());

        Lookup lookup = service.lookupFile(MEMBER, PROJECT_ID, "src/main/java/com/x/Foo.java");

        assertFalse(lookup.found());
        assertEquals(PathTranslationService.STATUS_NOT_INDEXED, lookup.status());
    }

    @Test
    void projectWithoutCanonicalRootIsRejectedWithoutGraphQuery() {
        readable(ADMIN, new Project(PROJECT_ID, "demo", null, "  ", "master", "root", 1L, 2L, "PRIVATE"));

        PathTranslationException e = assertThrows(PathTranslationException.class,
                () -> service.lookupFile(ADMIN, PROJECT_ID, "pom.xml"));

        assertEquals(409, e.code());
        verifyNoInteractions(catalog, fileLookup);
    }

    @Test
    void emptyOversizedOrBlankBatchIsRejectedWithoutGraphQuery() {
        readable(ADMIN, PROJECT);

        assertEquals(400, assertThrows(PathTranslationException.class,
                () -> service.resolve(ADMIN, PROJECT_ID, List.of())).code());
        assertEquals(400, assertThrows(PathTranslationException.class,
                () -> service.resolve(ADMIN, PROJECT_ID, null)).code());
        List<String> tooMany = java.util.Collections.nCopies(PathTranslationService.MAX_BATCH + 1, "a.java");
        assertEquals(400, assertThrows(PathTranslationException.class,
                () -> service.resolve(ADMIN, PROJECT_ID, tooMany)).code());
        assertEquals(Reject.BLANK, assertThrows(InvalidRepoPathException.class,
                () -> service.resolve(ADMIN, PROJECT_ID, java.util.Arrays.asList("a.java", " "))).reason());
        assertEquals(400, assertThrows(InvalidRepoPathException.class,
                () -> service.lookupFile(ADMIN, PROJECT_ID, "")).code());
        verifyNoInteractions(catalog, fileLookup);
    }

    @Test
    void outgoingTranslationStripsTheProjectRoot() {
        PathTranslationService bare = new PathTranslationService(null, null, null);

        assertEquals("src/main/java/com/x/Foo.java", bare.toRelative(ROOT, FOO));
        assertEquals("D:/other/x.java", bare.toRelative(ROOT, "D:/other/x.java"), "不在该项目根下的原样返回");
    }
}
