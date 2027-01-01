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
 * <p>两类替换规则：
 * <ul>
 *   <li><b>自由文本（绝对路径子串）</b>：只对「绝对路径」生成变体（原样/正反斜杠/小写/JSON 双反斜杠），
 *       按长度降序替换为 repo_id。相对/裸目录名（如 {@code user-service}、{@code external}）绝不能做子串替换，
 *       否则会把项目名、仓库名、普通文案里的同名片段破坏掉；</li>
 *   <li><b>结构化值 / ID 前缀</b>：
 *       <ul>
 *         <li>{@link #rewriteStructuredScope(String)}：路径键列（{@code project_path/scope}）的整值，
 *             支持逗号分隔列表，裸路径也按精确匹配映射；</li>
 *         <li>{@link #rewriteItemKey(String)}：{@code log:/arch:ai:/arch:rule:} 前缀的待办 key；</li>
 *         <li>{@link #rewriteLeading(String)}：图谱 ID / filePath 这类「以路径开头」的属性（{@code path:Class}、
 *             {@code path/src/A.java}），裸路径前缀也可安全替换（要求后接 {@code : / \} 或整值相等，
 *             不会动到 {@code external:FEIGN:user-service:...} 里的目标服务名）。</li>
 *       </ul>
 *   </li>
 * </ul>
 * 纯函数实现，便于单测。
 */
public final class V8PathRewriter {

    private V8PathRewriter() {
    }

    public record Pattern(String from, String to) {
    }

    /** 图谱里按「路径开头」书写的属性名集合（ID / 文件路径）；projectPath 单独整值映射。 */
    private static final Set<String> LEADING_PATH_PROPS = Set.of(
            "projectPath", "nodeId", "classId", "entryId", "componentId", "apiClientId",
            "frontendRouteId", "moduleId", "domainId", "serviceId", "sqlId", "outboundId",
            "checkpointId", "callerMethodNodeId", "methodNodeId", "filePath", "sourceFile",
            "xmlFilePath", "entryPoints"
    );

    public static final class Rules {
        private final List<Pattern> patterns;
        private final List<Pattern> prefixPatterns;
        private final Map<String, String> exactByRootKey;
        private final long patternCount;

        Rules(List<Pattern> patterns, List<Pattern> prefixPatterns, Map<String, String> exactByRootKey) {
            this.patterns = patterns;
            this.prefixPatterns = prefixPatterns;
            this.exactByRootKey = exactByRootKey;
            this.patternCount = patterns.size();
        }

        public List<Pattern> patterns() {
            return patterns;
        }

        public long patternCount() {
            return patternCount;
        }

        /** 自由文本重写（仅绝对路径变体）；没有命中时返回原对象。 */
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

        /** 整值精确映射：裸路径/相对路径也能命中；不匹配返回 null。 */
        public String exactRepoId(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            return exactByRootKey.get(V8Identity.rootKey(value));
        }

        /** 路径键列整值（支持逗号分隔多路径）；未命中映射的片段保持原样。 */
        public String rewriteStructuredScope(String value) {
            if (value == null || value.isEmpty()) {
                return value;
            }
            String exact = exactRepoId(value);
            if (exact != null) {
                return exact;
            }
            if (value.indexOf(',') < 0) {
                return value;
            }
            String[] parts = value.split(",", -1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                String part = parts[i];
                String trimmed = part.trim();
                String repoId = exactRepoId(trimmed);
                if (repoId != null) {
                    sb.append(repoId);
                } else {
                    sb.append(part);
                }
            }
            return sb.toString();
        }

        /** 待办 key（{@code log:<path>:<id>} / {@code arch:ai:<path>:<id>} / {@code arch:rule:<path>:<id>}）。 */
        public String rewriteItemKey(String value) {
            if (value == null || value.isEmpty()) {
                return value;
            }
            for (String prefix : List.of("log:", "arch:ai:", "arch:rule:")) {
                if (value.startsWith(prefix)) {
                    int lastColon = value.lastIndexOf(':');
                    if (lastColon > prefix.length()) {
                        String candidate = value.substring(prefix.length(), lastColon);
                        String repoId = exactRepoId(candidate);
                        if (repoId != null) {
                            return prefix + repoId + value.substring(lastColon);
                        }
                    }
                    break;
                }
            }
            return rewrite(value);
        }

        /**
         * 以路径开头的值（ID / 文件路径）：整值精确映射，或匹配最长已知路径变体且后接 {@code : / \}；
         * 支持裸路径前缀（如 {@code user-service:Class}），但不会替换中间片段（如 {@code external:FEIGN:user-service:...}）。
         */
        public String rewriteLeading(String value) {
            if (value == null || value.isEmpty()) {
                return value;
            }
            String exact = exactRepoId(value);
            if (exact != null) {
                return exact;
            }
            for (Pattern p : prefixPatterns) {
                String from = p.from();
                if (value.length() > from.length() && value.regionMatches(true, 0, from, 0, from.length())) {
                    char next = value.charAt(from.length());
                    if (next == ':' || next == '/' || next == '\\') {
                        return p.to() + value.substring(from.length());
                    }
                }
            }
            // 绝对路径变体（长度时已包含在 prefixPatterns）；兜底走自由文本重写
            return rewrite(value);
        }

        /** 属性值重写：路径/ID 属性走前缀规则，其余自由文本只替换绝对路径；集合递归处理。 */
        public Object rewriteProperty(String propertyName, Object value) {
            if (value == null) {
                return null;
            }
            boolean leading = propertyName != null && LEADING_PATH_PROPS.contains(propertyName);
            boolean exactProjectPath = "projectPath".equals(propertyName);
            if (value instanceof String s) {
                if (exactProjectPath) {
                    String exact = exactRepoId(s);
                    return exact != null ? exact : rewriteLeading(s);
                }
                return leading ? rewriteLeading(s) : rewrite(s);
            }
            if (value instanceof Collection<?> col) {
                if (col.isEmpty()) {
                    return value;
                }
                // 数值集合（向量等）不处理，保持原对象（性能关键）
                boolean hasString = false;
                for (Object item : col) {
                    if (item instanceof String || item instanceof Collection<?> || item instanceof String[]) {
                        hasString = true;
                        break;
                    }
                }
                if (!hasString) {
                    return value;
                }
                boolean changed = false;
                List<Object> out = new ArrayList<>(col.size());
                for (Object item : col) {
                    Object rewritten;
                    if (item instanceof String s) {
                        rewritten = exactProjectPath ? (exactRepoId(s) != null ? exactRepoId(s) : rewriteLeading(s))
                                : (leading ? rewriteLeading(s) : rewrite(s));
                    } else if (item instanceof Collection<?> || item instanceof String[]) {
                        rewritten = rewriteProperty(propertyName, item);
                    } else {
                        rewritten = item;
                    }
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
                    String s = arr[i];
                    if (s == null) {
                        out[i] = null;
                        continue;
                    }
                    out[i] = exactProjectPath ? (exactRepoId(s) != null ? exactRepoId(s) : rewriteLeading(s))
                            : (leading ? rewriteLeading(s) : rewrite(s));
                    if (out[i] != s) {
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
                    Object rw = item instanceof String s
                            ? (leading ? rewriteLeading(s) : rewrite(s)) : item;
                    Array.set(copy, i, rw);
                    if (rw != item) {
                        changed = true;
                    }
                }
                return changed ? copy : value;
            }
            return value;
        }

        /** 兼容旧调用：不区分属性名，自由文本规则（绝对路径子串）+ 集合递归。 */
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

    /** 是否看起来像绝对物理路径（Windows 盘符/UNC/POSIX 根）；裸目录名不算。 */
    public static boolean looksAbsolute(String path) {
        if (path == null) {
            return false;
        }
        String s = path.trim();
        if (s.isEmpty()) {
            return false;
        }
        if (s.startsWith("/") || s.startsWith("\\\\")) {
            return true;
        }
        return s.length() >= 3 && Character.isLetter(s.charAt(0)) && s.charAt(1) == ':'
                && (s.charAt(2) == '/' || s.charAt(2) == '\\');
    }

    /** rawPathToRepoId: 原始物理路径（任意写法）→ repo_id。 */
    public static Rules build(Map<String, String> rawPathToRepoId) {
        Map<String, String> freeTextFromTo = new LinkedHashMap<>();
        Map<String, String> prefixFromTo = new LinkedHashMap<>();
        Map<String, String> exactByRootKey = new LinkedHashMap<>();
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
                exactByRootKey.putIfAbsent(V8Identity.rootKey(trimmed), repoId);
                boolean absolute = looksAbsolute(trimmed);
                for (String variant : variants(trimmed)) {
                    if (variant.length() < 4) {
                        continue;
                    }
                    if (absolute) {
                        freeTextFromTo.putIfAbsent(variant, repoId);
                    }
                    prefixFromTo.putIfAbsent(variant, repoId);
                }
            }
        }
        List<Pattern> patterns = sortedPatterns(freeTextFromTo);
        List<Pattern> prefixPatterns = sortedPatterns(prefixFromTo);
        return new Rules(List.copyOf(patterns), List.copyOf(prefixPatterns), Map.copyOf(exactByRootKey));
    }

    private static List<Pattern> sortedPatterns(Map<String, String> fromTo) {
        List<Pattern> sorted = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : fromTo.entrySet()) {
            if (e.getKey().length() >= 4 && seen.add(e.getKey())) {
                sorted.add(new Pattern(e.getKey(), e.getValue()));
            }
        }
        sorted.sort((a, b) -> Integer.compare(b.from().length(), a.from().length()));
        return sorted;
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
