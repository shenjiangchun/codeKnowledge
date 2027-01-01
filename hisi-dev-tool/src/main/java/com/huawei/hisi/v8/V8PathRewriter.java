package com.huawei.hisi.v8;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 物理路径 → repo_id 的文本重写器（SQLite 文本列与 Neo4j 节点/关系属性共用）。
 *
 * <p>规则：对每个已知旧物理路径，生成常见书写变体（原样、正/反斜杠互换、小写），
 * 按长度降序做子串替换为 repo_id。因此 {@code projectPath}（整值）、节点 ID（{@code path:ClassName}）、
 * 文件路径（{@code path/src/A.java}）、JSON/文本内嵌路径都会变成 {@code repo_xxx...}。
 * 纯函数实现，便于单测。
 */
public final class V8PathRewriter {

    private V8PathRewriter() {
    }

    public record Pattern(String from, String to) {
    }

    public static final class Rules {
        private final List<Pattern> patterns;
        private final long patternCount;

        Rules(List<Pattern> patterns) {
            this.patterns = patterns;
            this.patternCount = patterns.size();
        }

        public List<Pattern> patterns() {
            return patterns;
        }

        public long patternCount() {
            return patternCount;
        }

        /** 重写一段文本；没有命中时返回原对象（引用相等），便于统计变更。 */
        public String rewrite(String value) {
            if (value == null || value.isEmpty() || patterns.isEmpty()) {
                return value;
            }
            String out = value;
            for (Pattern p : patterns) {
                if (out.indexOf(p.from()) >= 0) {
                    out = out.replace(p.from(), p.to());
                }
            }
            return out;
        }

        /** 重写属性值：String / List<String> / String[] 递归处理，其余类型原样返回。 */
        public Object rewriteProperty(Object value) {
            if (value == null) {
                return null;
            }
            if (value instanceof String s) {
                return rewrite(s);
            }
            if (value instanceof Collection<?> col) {
                boolean changed = false;
                List<Object> out = new ArrayList<>(col.size());
                for (Object item : col) {
                    Object rewritten = item instanceof String s ? rewrite(s)
                            : (item instanceof Collection<?> || item instanceof String[] ? rewriteProperty(item) : item);
                    if (rewritten != item && !(rewritten instanceof String rs && item instanceof String is && rs.equals(is))) {
                        changed = true;
                    }
                    out.add(rewritten);
                }
                return changed ? out : value;
            }
            if (value instanceof String[] arr) {
                String[] out = new String[arr.length];
                boolean changed = false;
                for (int i = 0; i < arr.length; i++) {
                    out[i] = rewrite(arr[i]);
                    if (out[i] != arr[i]) {
                        changed = true;
                    }
                }
                return changed ? out : value;
            }
            if (value.getClass().isArray()) {
                int len = Array.getLength(value);
                boolean changed = false;
                Object copy = Array.newInstance(value.getClass().getComponentType(), len);
                for (int i = 0; i < len; i++) {
                    Object item = Array.get(value, i);
                    Object rw = item instanceof String s ? rewrite(s) : item;
                    Array.set(copy, i, rw);
                    if (rw != item) {
                        changed = true;
                    }
                }
                return changed ? copy : value;
            }
            return value;
        }
    }

    /** rawPathToRepoId: 原始物理路径（任意写法）→ repo_id。 */
    public static Rules build(Map<String, String> rawPathToRepoId) {
        Map<String, String> fromTo = new LinkedHashMap<>();
        if (rawPathToRepoId != null) {
            for (Map.Entry<String, String> e : rawPathToRepoId.entrySet()) {
                String raw = e.getKey();
                String repoId = e.getValue();
                if (raw == null || repoId == null || repoId.isBlank()) {
                    continue;
                }
                String trimmed = raw.trim();
                if (trimmed.length() < 4 || "*".equals(trimmed)) {
                    continue;
                }
                for (String variant : variants(trimmed)) {
                    fromTo.putIfAbsent(variant, repoId);
                }
            }
        }
        List<Pattern> sorted = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : fromTo.entrySet()) {
            if (e.getKey().length() >= 4 && seen.add(e.getKey())) {
                sorted.add(new Pattern(e.getKey(), e.getValue()));
            }
        }
        sorted.sort((a, b) -> Integer.compare(b.from().length(), a.from().length()));
        return new Rules(List.copyOf(sorted));
    }

    /** 一个物理路径的常见书写变体（去重）。 */
    static Set<String> variants(String path) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String fwd = V8Identity.normalize(path);
        if (fwd.isEmpty()) {
            return out;
        }
        out.add(path.trim());
        out.add(fwd);
        out.add(fwd.replace('/', '\\'));
        // JSON 文本里反斜杠会被转义成两个：C:\\Users\\...
        out.add(fwd.replace("/", "\\\\"));
        // 去掉末尾斜杠后的写法（normalize 已去）
        String lower = fwd.toLowerCase(Locale.ROOT);
        out.add(lower);
        out.add(lower.replace('/', '\\'));
        out.add(lower.replace("/", "\\\\"));
        String rawTrim = path.trim();
        out.add(rawTrim.toLowerCase(Locale.ROOT));
        out.add(rawTrim.replace('/', '\\').toLowerCase(Locale.ROOT));
        return out;
    }
}
