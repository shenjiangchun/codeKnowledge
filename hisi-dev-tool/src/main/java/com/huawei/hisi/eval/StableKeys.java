package com.huawei.hisi.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * golden 的稳定键工具：{@code FQCN#methodName}。
 *
 * <p>nodeId 含签名字符串哈希（{@code KnowledgeGraphBuilder} 生成），方法签名/项目路径
 * 变化都会变——不能当黄金键。FQCN#method 在类不改名、方法不改名的情况下跨重建稳定；
 * 评分时按稳定键回查当前图谱，查不到按比例把用例标 {@code STALE_GOLDEN}。
 */
public final class StableKeys {

    private StableKeys() {
    }

    /** 从 affected_entries / methods_to_modify 里的条目取稳定键。 */
    public static String of(Map<?, ?> node) {
        Object cn = node.get("className");
        Object mn = node.get("methodName");
        if (!(cn instanceof String c) || !(mn instanceof String m) || c.isBlank() || m.isBlank()) {
            return null;
        }
        return c + "#" + m;
    }

    /** 从 golden_json 提取全部稳定键（target/direct/indirect 三个集合）。 */
    public static Map<String, List<String>> extract(Map<String, Object> golden) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put("target", keysOf(golden.get("target_methods")));
        out.put("direct", keysOf(sideOf(golden.get("affected_entries"), "direct")));
        out.put("indirect", keysOf(sideOf(golden.get("affected_entries"), "indirect")));
        return out;
    }

    /** 从 impact 节点输出构造 golden 骨架（稳定键版）。 */
    public static Map<String, Object> fromImpactOutput(Map<String, Object> output) {
        Map<String, Object> golden = new LinkedHashMap<>();
        golden.put("target_methods", keysOf(output.get("methods_to_modify")));
        Map<String, Object> affected = new LinkedHashMap<>();
        affected.put("direct", keysOf(sideOf(output.get("affected_entries"), "direct")));
        affected.put("indirect", keysOf(sideOf(output.get("affected_entries"), "indirect")));
        golden.put("affected_entries", affected);
        return golden;
    }

    private static Object sideOf(Object affected, String side) {
        if (affected instanceof Map<?, ?> m) {
            return m.get(side);
        }
        return null;
    }

    private static List<String> keysOf(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                String k = of(m);
                if (k != null) out.add(k);
            } else if (item instanceof String s && !s.isBlank()) {
                out.add(s);
            }
        }
        return List.copyOf(out);
    }
}
