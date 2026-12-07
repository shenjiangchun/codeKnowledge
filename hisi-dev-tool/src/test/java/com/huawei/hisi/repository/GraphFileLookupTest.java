package com.huawei.hisi.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/** v6.0 2.1：按规范文件路径取图谱节点。 */
class GraphFileLookupTest {

    private static final String ROOT = "D:/p";
    private static final String FILE = ROOT + "/src/Foo.java";

    private GraphFileLookup lookup;

    @BeforeEach
    void setUp() {
        lookup = spy(new GraphFileLookup(null));
    }

    /** 先把全部标签置空，再按需覆盖（spy 上没替身的标签会走真实方法，而这里没有 Neo4jClient）。 */
    private void labelReturns(String label, List<Map<String, Object>> rows) {
        for (String each : GraphPathCatalog.FILE_LABELS) {
            doReturn(List.of()).when(lookup).fetchRows(each, ROOT, FILE);
        }
        doReturn(rows).when(lookup).fetchRows(label, ROOT, FILE);
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }

    @Test
    void asksEveryFileLabelWithTheCanonicalPathAndNamesTheNodes() {
        labelReturns("Class", List.of(row("className", "com.x.Foo", "startLine", 3L, "endLine", 40L, "filePath", FILE)));
        doReturn(List.of(
                        row("className", "com.x.Foo", "methodName", "bar", "startLine", 10L, "endLine", 12L, "filePath", FILE),
                        row("className", "com.x.Foo", "methodName", "baz", "startLine", 14L, "endLine", 15L, "filePath", FILE)))
                .when(lookup).fetchRows("Method", ROOT, FILE);
        doReturn(List.of(row("componentName", "foo-starter", "filePath", FILE)))
                .when(lookup).fetchRows("Component", ROOT, FILE);
        doReturn(List.of(row("filePath", FILE)))
                .when(lookup).fetchRows("ChurnNode", ROOT, FILE);

        List<Map<String, Object>> nodes = lookup.nodesInFile(ROOT, FILE);

        assertEquals(List.of("Class", "Method", "Method", "Component", "ChurnNode"),
                nodes.stream().map(n -> n.get("label")).toList());
        assertEquals("com.x.Foo", nodes.get(0).get("name"));
        assertEquals("com.x.Foo.bar", nodes.get(1).get("name"));
        assertEquals("com.x.Foo.baz", nodes.get(2).get("name"));
        assertEquals("foo-starter", nodes.get(3).get("name"));
        assertNull(nodes.get(4).get("name"), "没有名字属性的节点留空");
        assertEquals(10L, nodes.get(1).get("startLine"));
        // filePath 仍是规范路径：回译由翻译层负责
        assertEquals(FILE, nodes.get(1).get("filePath"));
    }

    @Test
    void unknownFileYieldsNoNodes() {
        labelReturns("Class", List.of());

        assertTrue(lookup.nodesInFile(ROOT, FILE).isEmpty());
    }
}
