package com.huawei.hisi.knowledgegraph.service;

import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 微服务身份：从被分析项目的配置文件里读出「这个服务叫什么、对外路径前缀是什么」。
 *
 * <p>跨服务匹配要按「服务名 + 接口全限定名」做，前提是图谱里有真实的微服务身份。
 * 本类解析 {@code bootstrap*.yml|properties} / {@code application*.yml|properties}（含 profile 变体），
 * 取 {@code spring.application.name}、{@code server.servlet.context-path}、
 * Dubbo 的 {@code dubbo.application.name} 与 gRPC 端口等；{@code ${a.b}} 占位符按
 * 「同一服务配置 → 环境变量名」的顺序解析，环境变量只登记名字不取值（构建机上的环境变量不代表运行环境）。
 * 解析不到的项目回退为目录名，并标记 {@code source=dirname}，让匹配策略能据此降低置信度。
 */
@Component
@Slf4j
public class ServiceManifestResolver {

    /** 一个已建图项目的服务身份。 */
    @Data
    @Builder
    public static class ServiceManifest {
        /** spring.application.name（解析不到则目录名） */
        private String serviceName;
        /** server.servlet.context-path，统一成以 / 开头、不以 / 结尾，或空串 */
        private String contextPath;
        /** 身份来源：manifest=配置文件里读到的；feign-name=只有别人 Feign 里提到过；dirname=回退目录名 */
        private String source;
        /** dubbo.application.name（没配则与 serviceName 相同） */
        private String dubboApplicationName;
        /** 没解析出来的占位符名字（环境变量类），只登记 */
        private List<String> unresolvedPlaceholders;
        /** 读到配置的文件相对路径 */
        private List<String> sources;
        /** 扁平化后的全部配置属性（键小写）：供出站调用扫描把 {@code @Value("${key}")} 对回项目自己的配置 */
        private Map<String, String> flatProperties;
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");
    private static final List<String> MANIFEST_GLOBS = List.of(
            "bootstrap*.yml", "bootstrap*.yaml", "bootstrap*.properties",
            "application*.yml", "application*.yaml", "application*.properties");

    /** 解析不区分大小写的扁平属性键 → 值（所有 profile 文件合并，后面的覆盖前面的）。 */
    public ServiceManifest resolve(Path projectRoot) {
        Map<String, String> props = new LinkedHashMap<>();
        List<String> sources = new ArrayList<>();
        collect(projectRoot, "", props, sources, 0);

        List<String> unresolved = new ArrayList<>();
        String appName = resolveValue(props.get("spring.application.name"), props, unresolved);
        String rawContextPath = firstNonNull(props.get("server.servlet.context-path"), props.get("server.servlet.context_path"));
        rawContextPath = firstNonNull(rawContextPath, props.get("server.context-path"));
        String contextPath = resolveValue(rawContextPath, props, unresolved);
        String dubboName = resolveValue(props.get("dubbo.application.name"), props, unresolved);

        String dirName = projectRoot.getFileName() == null ? projectRoot.toString() : projectRoot.getFileName().toString();
        String source;
        if (appName == null || appName.isBlank()) {
            appName = dirName;
            source = "dirname";
        } else {
            source = "manifest";
        }
        return ServiceManifest.builder()
                .serviceName(appName)
                .contextPath(normalizeContextPath(contextPath))
                .source(source)
                .dubboApplicationName(dubboName == null || dubboName.isBlank() ? appName : dubboName)
                .unresolvedPlaceholders(unresolved)
                .sources(sources)
                .flatProperties(props)
                .build();
    }

    private void collect(Path dir, String prefix, Map<String, String> props, List<String> sources, int depth) {
        if (depth > 6 || !Files.isDirectory(dir)) {
            return;
        }
        // 先读本目录的配置文件，再进子目录：模块级配置覆盖父级（父目录先读）
        List<Path> configs = new ArrayList<>();
        List<Path> subdirs = new ArrayList<>();
        try (Stream<Path> children = Files.list(dir)) {
            children.forEach(p -> {
                String name = p.getFileName().toString();
                if (Files.isDirectory(p)) {
                    if (!name.equals("node_modules") && !name.equals("target") && !name.equals("build")
                            && !name.equals(".git") && !name.equals(".idea") && !name.equals("dist")) {
                        subdirs.add(p);
                    }
                } else if (isManifestFile(name)) {
                    configs.add(p);
                }
            });
        } catch (IOException e) {
            log.debug("[ServiceManifest] 无法列出目录 {}: {}", dir, e.getMessage());
            return;
        }
        // profile 变体（application-prod.yml）排在基础文件之后，覆盖基础文件
        configs.sort((a, b) -> profileRank(a.getFileName().toString()) - profileRank(b.getFileName().toString()));
        for (Path config : configs) {
            Map<String, Object> loaded = load(config);
            if (loaded == null) {
                continue;
            }
            sources.add(prefix + config.getFileName().toString());
            flatten("", loaded, props);
        }
        for (Path sub : subdirs) {
            collect(sub, prefix + sub.getFileName() + "/", props, sources, depth + 1);
        }
    }

    private static int profileRank(String fileName) {
        return fileName.contains("-") ? 1 : 0;
    }

    private static boolean isManifestFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".yml") || lower.endsWith(".yaml") || lower.endsWith(".properties"))) {
            return false;
        }
        String base = lower.replaceAll("\\.(yml|yaml|properties)$", "");
        return base.equals("application") || base.startsWith("application-")
                || base.equals("bootstrap") || base.startsWith("bootstrap-");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> load(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try (InputStream in = Files.newInputStream(file)) {
            if (name.endsWith(".properties")) {
                java.util.Properties p = new java.util.Properties();
                p.load(in);
                Map<String, Object> map = new LinkedHashMap<>();
                p.forEach((k, v) -> map.put(String.valueOf(k), String.valueOf(v)));
                return map;
            }
            LoaderOptions options = new LoaderOptions();
            options.setMaxAliasesForCollections(50);
            options.setCodePointLimit(8 * 1024 * 1024);
            Object loaded = new Yaml(options).load(in);
            return loaded instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        } catch (Exception e) {
            log.debug("[ServiceManifest] 跳过无法解析的配置 {}: {}", file, e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void flatten(String prefix, Map<String, Object> node, Map<String, String> out) {
        for (Map.Entry<String, Object> e : node.entrySet()) {
            String key = (prefix.isEmpty() ? "" : prefix + ".") + e.getKey();
            // 属性键统一成小写并保留中划线（Spring 的 relaxed binding 两种写法都认，查询侧同时查两种）
            if (e.getValue() instanceof Map<?, ?> child) {
                flatten(key, (Map<String, Object>) child, out);
            } else if (e.getValue() instanceof List<?>) {
                // 列表类配置（路由、topic 列表等）不属于服务身份，跳过
            } else if (e.getValue() != null) {
                out.put(key.toLowerCase(Locale.ROOT), String.valueOf(e.getValue()));
            }
        }
    }

    /** 解析 `${key}` / `${key:default}`：先查同服务的配置，再查环境变量名；都没有则登记未解析。 */
    static String resolveValue(String raw, Map<String, String> props, List<String> unresolved) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty() || value.startsWith("#")) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(value);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(value, last, m.start());
            String key = m.group(1).trim();
            String fallback = m.group(2);
            String resolved = props.get(key.toLowerCase(Locale.ROOT));
            if (resolved != null && !resolved.isEmpty()) {
                sb.append(resolved);
            } else if (fallback != null && !fallback.isEmpty()) {
                sb.append(fallback);
            } else {
                unresolved.add(key);
                return null;   // 整个值不可信时不返回半截值
            }
            last = m.end();
        }
        sb.append(value.substring(last));
        return sb.toString().trim();
    }

    static String normalizeContextPath(String path) {
        if (path == null) {
            return "";
        }
        String p = path.trim();
        if (p.isEmpty() || p.equals("/")) {
            return "";
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p.replaceAll("/+$", "");
    }

    private static String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    /** 找出某个目录下所有 {@code src/main/resources} 里的配置文件（供测试与诊断）。 */
    public List<String> listManifestFiles(Path projectRoot) {
        List<String> sources = new ArrayList<>();
        collect(projectRoot, "", new LinkedHashMap<>(), sources, 0);
        return sources;
    }

    static Optional<String> lookup(Map<String, String> props, String key) {
        return Optional.ofNullable(props.get(key.toLowerCase(Locale.ROOT)));
    }
}
