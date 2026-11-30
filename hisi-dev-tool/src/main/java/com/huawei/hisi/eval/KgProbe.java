package com.huawei.hisi.eval;

import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按稳定键回查当前图谱：{@code FQCN#methodName} 在项目内是否还解析得到方法节点。
 * 解析不到的比例过高 = golden 已漂移（类改名/删除/项目路径变化），用例标 STALE_GOLDEN。
 */
@Component
public class KgProbe {

    private final Neo4jMethodNodeRepository methodNodeRepository;

    public KgProbe(Neo4jMethodNodeRepository methodNodeRepository) {
        this.methodNodeRepository = methodNodeRepository;
    }

    /** 逐个稳定键查：className 精确 + methodName 精确 + projectPath 精确。 */
    public Map<String, Boolean> resolve(String projectPath, List<String> stableKeys) {
        Map<String, Boolean> out = new HashMap<>();
        if (stableKeys.isEmpty()) return out;
        // 按 className 分组，一次查一个类，内存里按 methodName 过滤
        Map<String, Set<String>> methodsByClass = new HashMap<>();
        for (String key : stableKeys) {
            String cls = key.substring(0, key.indexOf('#'));
            methodsByClass.computeIfAbsent(cls, k -> new HashSet<>()).add(key);
        }
        for (Map.Entry<String, Set<String>> e : methodsByClass.entrySet()) {
            List<MethodNode> methods = methodNodeRepository.findByProjectPathAndClassName(projectPath, e.getKey());
            Set<String> existing = new HashSet<>();
            for (MethodNode m : methods) {
                if (m.getMethodName() != null) existing.add(e.getKey() + "#" + m.getMethodName());
            }
            for (String key : e.getValue()) {
                out.put(key, existing.contains(key));
            }
        }
        return out;
    }
}
