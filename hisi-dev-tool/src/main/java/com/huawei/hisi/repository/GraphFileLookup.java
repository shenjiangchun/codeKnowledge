package com.huawei.hisi.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按规范文件路径查图谱节点（v6.0 team-platform 2.1 路径翻译层的「查图谱」一步）。
 * 入参是翻译后的规范路径；出参里的 {@code filePath} 仍是规范路径，回译由调用方（翻译层）负责。
 *
 * <p>逐标签查询而不是一次全图扫描：标签名是常量，且 Class / Method / Component / ChurnNode 上都有
 * projectPath 索引，可以直接走索引定位到项目再按 filePath 过滤。</p>
 */
@Component
@RequiredArgsConstructor
public class GraphFileLookup {

    private static final String NODE_QUERY = """
            MATCH (n:%s) WHERE n.projectPath = $root AND n.filePath = $path
            RETURN n.className AS className, n.componentName AS componentName, n.methodName AS methodName,
                   n.startLine AS startLine, n.endLine AS endLine, n.filePath AS filePath
            ORDER BY n.startLine
            """;

    private final Neo4jClient neo4jClient;

    /** 某文件路径下的全部节点记录（每条含 label / name / startLine / endLine / filePath）。 */
    public List<Map<String, Object>> nodesInFile(String canonicalRoot, String canonicalFilePath) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (String label : GraphPathCatalog.FILE_LABELS) {
            for (Map<String, Object> row : fetchRows(label, canonicalRoot, canonicalFilePath)) {
                nodes.add(toNode(label, row));
            }
        }
        return nodes;
    }

    /** 某标签下该文件的节点行；单列出来便于测试替身（不用模拟 Neo4jClient 的流式调用链）。 */
    Collection<Map<String, Object>> fetchRows(String label, String canonicalRoot, String canonicalFilePath) {
        String cypher = String.format(NODE_QUERY, label);
        return neo4jClient.query(cypher)
                .bind(canonicalRoot).to("root")
                .bind(canonicalFilePath).to("path")
                .fetch().all();
    }

    private static Map<String, Object> toNode(String label, Map<String, Object> row) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("label", label);
        String className = string(row.get("className"));
        String methodName = string(row.get("methodName"));
        String name = className;
        if (methodName != null) {
            name = (className == null ? "" : className + ".") + methodName;
        }
        if (name == null) {
            name = string(row.get("componentName"));
        }
        node.put("name", name);
        node.put("startLine", row.get("startLine"));
        node.put("endLine", row.get("endLine"));
        node.put("filePath", string(row.get("filePath")));
        return node;
    }

    private static String string(Object value) {
        return value == null ? null : value.toString();
    }
}
