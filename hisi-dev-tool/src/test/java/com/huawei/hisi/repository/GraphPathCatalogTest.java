package com.huawei.hisi.repository;

import com.huawei.hisi.neo4j.model.ChurnNode;
import com.huawei.hisi.neo4j.model.ClassNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.DataModelNode;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.repository.GraphPathCatalog.Snapshot;
import org.junit.jupiter.api.Test;
import org.springframework.data.neo4j.core.schema.Node;
import org.springframework.data.neo4j.core.schema.Property;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** v6.0 2.1：图谱已收录路径目录（大小写折叠映射）与缓存。 */
class GraphPathCatalogTest {

    private static final String ROOT = "D:/p";

    /** 不带 TTL 的实例：快照常驻，直到 evictAll。 */
    private final GraphPathCatalog pinned = spy(new GraphPathCatalog(null, Long.MAX_VALUE));

    private void graphReturns(GraphPathCatalog catalog, Map<String, List<String>> pathsByLabel) {
        for (String label : GraphPathCatalog.FILE_LABELS) {
            doReturn(pathsByLabel.getOrDefault(label, List.of())).when(catalog).fetchIndexedPaths(label, ROOT);
        }
    }

    @Test
    void snapshotFoldsCaseAndPrefersExactMatch() {
        Snapshot snapshot = Snapshot.of(List.of(
                "D:/p/src/Foo.java",
                "D:/p/src/foo.java",
                "D:/p/src/服务 订单.java",
                "D:/p/README.md"));

        assertTrue(snapshot.contains("D:/p/src/Foo.java"));
        assertTrue(snapshot.contains("D:/p/SRC/FOO.java"), "大小写变体也算已收录");
        assertTrue(snapshot.contains("D:/p/src/服务 订单.java"));
        assertFalse(snapshot.contains("D:/p/src/Bar.java"));

        assertEquals("D:/p/src/Foo.java", snapshot.actualPath("D:/p/src/Foo.java"));
        assertEquals("D:/p/src/Foo.java", snapshot.actualPath("D:/p/src/FOO.java"), "折叠回图谱里的写法");
        assertEquals("D:/p/src/Foo.java", snapshot.actualPath("D:/p/Src/Foo.Java"));
        // 服务器上确有两个只差大小写的文件：逐字命中优先，不串
        assertEquals("D:/p/src/foo.java", snapshot.actualPath("D:/p/src/foo.java"));
        // 逐字都不命中时落到同一个代表值（字典序最小），不随加载顺序变
        assertEquals("D:/p/src/Foo.java", snapshot.actualPath("D:/p/src/FOO.JAVA"));
        assertEquals("D:/p/src/Bar.java", snapshot.actualPath("D:/p/src/Bar.java"), "未收录的原样返回");
        assertEquals(4, snapshot.size());
        assertFalse(snapshot.isEmpty());
    }

    @Test
    void loadsEachLabelOncePerRootAndCachesTheSnapshot() {
        Map<String, List<String>> byLabel = new LinkedHashMap<>();
        byLabel.put("Class", List.of(ROOT + "/a.java", ROOT + "/b.java"));
        byLabel.put("Method", List.of(ROOT + "/a.java"));
        byLabel.put("DataModel", List.of(ROOT + "/mapper/Order.xml"));
        graphReturns(pinned, byLabel);

        Snapshot first = pinned.get("D:\\p\\");
        Snapshot second = pinned.get(ROOT);

        assertSame(first, second, "TTL 内复用同一份快照");
        assertEquals(3, first.size());
        assertTrue(first.contains(ROOT + "/A.JAVA"));
        assertTrue(first.contains(ROOT + "/mapper/order.XML"));
        for (String label : GraphPathCatalog.FILE_LABELS) {
            verify(pinned, times(1)).fetchIndexedPaths(label, ROOT);
        }
    }

    @Test
    void evictAllForcesReload() {
        graphReturns(pinned, Map.of("Class", List.of(ROOT + "/a.java")));
        assertEquals(1, pinned.get(ROOT).size());

        pinned.evictAll();
        graphReturns(pinned, Map.of("Class", List.of(ROOT + "/a.java", ROOT + "/New.java")));
        assertEquals(2, pinned.get(ROOT).size());
    }

    @Test
    void expiredSnapshotIsReloaded() {
        GraphPathCatalog expiring = spy(new GraphPathCatalog(null, 0L));
        graphReturns(expiring, Map.of("Class", List.of(ROOT + "/a.java")));
        assertEquals(1, expiring.get(ROOT).size());

        graphReturns(expiring, Map.of("Class", List.of(ROOT + "/a.java", ROOT + "/New.java")));
        assertEquals(2, expiring.get(ROOT).size(), "TTL 到期后重新加载");
    }

    @Test
    void emptyCatalogMeansNothingIndexed() {
        graphReturns(pinned, Map.of());

        Snapshot snapshot = pinned.get(ROOT);

        assertTrue(snapshot.isEmpty());
        assertFalse(snapshot.contains(ROOT + "/a.java"));
        assertEquals(ROOT + "/a.java", snapshot.actualPath(ROOT + "/a.java"));
    }

    @Test
    void fallsBackToPreviousSnapshotWhenGraphReadFails() {
        GraphPathCatalog expiring = spy(new GraphPathCatalog(null, 0L));
        graphReturns(expiring, Map.of("Class", List.of(ROOT + "/a.java")));
        Snapshot before = expiring.get(ROOT);
        for (String label : GraphPathCatalog.FILE_LABELS) {
            doThrow(new RuntimeException("neo4j down")).when(expiring).fetchIndexedPaths(label, ROOT);
        }

        Snapshot degraded = expiring.get(ROOT);

        assertSame(before, degraded, "图谱暂不可读时沿用过期快照");
        assertEquals(1, degraded.size());
    }

    @Test
    void graphFailureWithoutPreviousSnapshotPropagates() {
        GraphPathCatalog fresh = spy(new GraphPathCatalog(null, Long.MAX_VALUE));
        for (String label : GraphPathCatalog.FILE_LABELS) {
            doThrow(new RuntimeException("neo4j down")).when(fresh).fetchIndexedPaths(label, ROOT);
        }

        assertThrows(RuntimeException.class, () -> fresh.get(ROOT), "从没加载成功过：不伪造空目录");
    }

    /** 目录取的标签必须正好是「同时带 filePath 和 projectPath」的节点类型，新增这类节点时这里先红。 */
    @Test
    void fileLabelsMatchTheNodeTypesThatCarryAFilePath() {
        List<Class<?>> models = List.of(ClassNode.class, MethodNode.class, ComponentNode.class,
                DataModelNode.class, ChurnNode.class);

        Set<String> labels = models.stream().map(c -> c.getAnnotation(Node.class).value()[0]).collect(Collectors.toSet());

        assertEquals(Set.copyOf(GraphPathCatalog.FILE_LABELS), labels);
        for (Class<?> model : models) {
            Set<String> properties = Arrays.stream(model.getDeclaredFields())
                    .map(f -> f.getAnnotation(Property.class))
                    .filter(a -> a != null)
                    .map(Property::value)
                    .collect(Collectors.toSet());
            assertTrue(properties.containsAll(Set.of("filePath", "projectPath")),
                    model.getSimpleName() + " 应同时带 filePath 和 projectPath");
        }
    }
}
