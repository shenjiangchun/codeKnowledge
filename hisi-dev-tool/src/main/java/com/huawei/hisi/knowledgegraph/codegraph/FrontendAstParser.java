package com.huawei.hisi.knowledgegraph.codegraph;

import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.FrontendRouteNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 前端 AST 解析器（轻量正则实现）。
 *
 * <p>扫描前端源码字符串（.vue / .ts），提取两类图谱实体：</p>
 * <ul>
 *   <li>{@code ApiClient}：axios request.get/post/put/delete/patch(...) 与 fetch(...) 调用点</li>
 *   <li>{@code FrontendRoute}：vue-router 路由表中的 {@code path + component} 条目</li>
 * </ul>
 *
 * <p>说明：codegraph sidecar 不产出 HTTP 调用点语义（其节点 kind 仅
 * function/method/component/route），故 ApiClient/FrontendRoute 由本解析器
 * 直接扫描前端源码提取。前端 URL 为字符串字面量/模板（已核对 request.ts + api/*.ts），
 * 正则匹配足以覆盖；引入 @vue/compiler-sfc 到 Java 侧不可行，起 Node 子进程过重，
 * 故采用轻量正则实现（极简优先）。</p>
 */
@Slf4j
@Component
public class FrontendAstParser {

    /** request.get/post/put/delete/patch<T>('<url>'|`<url>`|常量或 + 拼接) 与 axios./http./api. 同构调用 */
    private static final Pattern REQUEST_CALL = Pattern.compile(
        "(request|axios|http|api)\\.(get|post|put|delete|patch)\\s*(?:<[^>]*>)?\\s*\\(\\s*(?:"
            + "(['\"`])([^'\"`]+)\\3"                                  // 引号字面量 / 模板
            + "|([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*(?:\\s*\\+\\s*(?:['\"`][^'\"`]+['\"`]|[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*))*)"
            + ")"
    );
    /** fetch('<url>'|`<url>`) */
    private static final Pattern FETCH_CALL = Pattern.compile(
        "fetch\\s*\\(\\s*(['\"`])([^'\"`]+)\\1"
    );
    /** axios 风格的配置对象：request({ url: '…', method: 'post' }) */
    private static final Pattern CONFIG_CALL = Pattern.compile(
        "(request|axios|http|api)\\s*\\(\\s*\\{\\s*url\\s*:\\s*(['\"`])([^'\"`]+)\\2\\s*(?:,\\s*method\\s*:\\s*['\"]([a-zA-Z]+)['\"])?"
    );

    /** vue-router 路由条目：path: '...', 相邻的 component: () => import('.../Xxx.vue') */
    private static final Pattern ROUTE_PATH = Pattern.compile(
        "path:\\s*(['\"`])([^'\"`]+)\\1"
    );
    private static final Pattern ROUTE_COMPONENT = Pattern.compile(
        "component:\\s*\\(\\)\\s*=>\\s*import\\s*\\(\\s*(['\"`])[^'\"`]*/([^/'\"]+)\\.(?:vue|tsx|ts)\\1"
    );

    /**
     * 解析结果：ApiClient 节点 + FrontendRoute 节点 + Component 节点。
     */
    public record ParseResult(List<ApiClientNode> apiClients, List<FrontendRoute> frontendRoutes,
                              List<ComponentNode> components) {
    }

    /**
     * 前端路由中间结构（path + componentName，未生成节点 ID）。
     */
    public record FrontendRoute(String path, String name, String componentName) {
    }

    /**
     * 解析单文件源码（只做同文件常量解析：字面量照常提取，常量引用按同文件 const 求值）。
     *
     * @param source      源码内容
     * @param projectPath 前端项目路径
     * @param sourceFile  相对/绝对源文件路径（用于节点唯一标识）
     */
    public ParseResult parseSource(String source, String projectPath, String sourceFile) {
        return parseSource(source, projectPath, sourceFile, new TsConstantResolver(null, List.of()));
    }

    /**
     * 解析单文件源码。
     *
     * @param resolver 项目级常量解析器（可 null：常量不解析，只提取字面量）
     */
    public ParseResult parseSource(String source, String projectPath, String sourceFile, TsConstantResolver resolver) {
        List<ApiClientNode> apiClients = new ArrayList<>();
        List<FrontendRoute> routes = new ArrayList<>();
        List<ComponentNode> components = new ArrayList<>();

        if (source == null || source.isBlank()) {
            return new ParseResult(apiClients, routes, components);
        }

        // 1. ApiClient：request.* / axios.* / http.* / api.* / fetch / 配置对象
        String componentName = deriveComponentName(sourceFile);
        Matcher req = REQUEST_CALL.matcher(source);
        while (req.find()) {
            String method = req.group(2).toUpperCase();
            String rawUrl = req.group(4) != null ? req.group(4) : req.group(5);
            String url = resolveUrl(rawUrl, source, sourceFile, req.start(), resolver);
            apiClients.add(ApiClientNode.builder()
                .apiClientId(ApiClientNode.generateApiClientId(projectPath, sourceFile, method, url))
                .method(method)
                .url(url)
                .sourceFile(sourceFile)
                .componentName(componentName)
                .projectPath(projectPath)
                .language("typescript")
                .build());
        }
        // 1b. ApiClient：fetch 调用（默认 GET）
        Matcher fetch = FETCH_CALL.matcher(source);
        while (fetch.find()) {
            String url = resolveUrl(fetch.group(2), source, sourceFile, fetch.start(), resolver);
            apiClients.add(ApiClientNode.builder()
                .apiClientId(ApiClientNode.generateApiClientId(projectPath, sourceFile, "GET", url))
                .method("GET")
                .url(url)
                .sourceFile(sourceFile)
                .componentName(componentName)
                .projectPath(projectPath)
                .language("typescript")
                .build());
        }
        // 1c. ApiClient：配置对象风格 request({ url: '…', method: 'post' })
        Matcher config = CONFIG_CALL.matcher(source);
        while (config.find()) {
            String method = config.group(4) == null ? "GET" : config.group(4).toUpperCase();
            String url = resolveUrl(config.group(3), source, sourceFile, config.start(), resolver);
            apiClients.add(ApiClientNode.builder()
                .apiClientId(ApiClientNode.generateApiClientId(projectPath, sourceFile, method, url))
                .method(method)
                .url(url)
                .sourceFile(sourceFile)
                .componentName(componentName)
                .projectPath(projectPath)
                .language("typescript")
                .build());
        }

        // 2. FrontendRoute：vue-router 路由表（仅 router 文件）
        if (sourceFile != null && sourceFile.contains("router")) {
            Matcher pathMatcher = ROUTE_PATH.matcher(source);
            Matcher compMatcher = ROUTE_COMPONENT.matcher(source);
            List<String> paths = new ArrayList<>();
            while (pathMatcher.find()) {
                paths.add(pathMatcher.group(2));
            }
            List<String> comps = new ArrayList<>();
            while (compMatcher.find()) {
                comps.add(compMatcher.group(2));
            }
            int n = Math.min(paths.size(), comps.size());
            for (int i = 0; i < n; i++) {
                routes.add(new FrontendRoute(paths.get(i), null, comps.get(i)));
            }
        }

        // 3. Component：每个 .vue 文件本身是一个前端组件实体
        if (sourceFile != null && sourceFile.endsWith(".vue")) {
            String cn = deriveComponentName(sourceFile);
            if (cn != null && !cn.isBlank()) {
                components.add(ComponentNode.builder()
                    .componentId(ComponentNode.generateComponentId(projectPath, cn))
                    .componentName(cn)
                    .filePath(sourceFile)
                    .projectPath(projectPath)
                    .language("typescript")
                    .framework("vue")
                    .build());
            }
        }

        return new ParseResult(apiClients, routes, components);
    }

    /**
     * 将解析结果转换为可落库的 FrontendRouteNode 列表。
     */
    public List<FrontendRouteNode> toFrontendRouteNodes(ParseResult result, String projectPath) {
        List<FrontendRouteNode> nodes = new ArrayList<>();
        for (FrontendRoute r : result.frontendRoutes()) {
            nodes.add(FrontendRouteNode.builder()
                .frontendRouteId(FrontendRouteNode.generateFrontendRouteId(projectPath, r.path()))
                .path(r.path())
                .name(r.name())
                .componentName(r.componentName())
                .projectPath(projectPath)
                .build());
        }
        return nodes;
    }

    /**
     * 从源文件路径推导组件名。
     * 仅当 sourceFile 是 .vue 文件（组件内直调）时返回组件名（去扩展名的文件名）；
     * api/*.ts 封装层调用返回 null（无法静态确定是哪个组件 import 了它）。
     */
    private static String deriveComponentName(String sourceFile) {
        if (sourceFile == null || !sourceFile.endsWith(".vue")) {
            return null;
        }
        String base = sourceFile;
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int dot = base.lastIndexOf('.');
        if (dot >= 0) {
            base = base.substring(0, dot);
        }
        return base;
    }

    /** URL 里的常量引用（USER_URL / API_BASE + '/x' / `${API_BASE}/x`）换成真实值；没有解析器或解不出保持原样。 */
    private static String resolveUrl(String url, String source, String sourceFile, int matchStart, TsConstantResolver resolver) {
        if (resolver == null || url == null) return url;
        try {
            int line = source.substring(0, matchStart).split("\\R", -1).length;
            return resolver.resolveUrl(url, sourceFile, source, line);
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * 遍历前端项目目录，解析所有 {@code .ts/.tsx/.js/.jsx/.vue} 源文件，
     * 聚合出 ApiClient 节点与 FrontendRoute 中间结构。常量解析跨文件（import 追踪）。
     *
     * @param directoryPath 前端项目根目录
     * @param projectPath   前端项目路径（用于节点唯一标识）
     * @return 聚合后的解析结果；目录不存在或遍历失败时返回空结果
     */
    public ParseResult parseDirectory(String directoryPath, String projectPath) {
        List<ApiClientNode> apiClients = new ArrayList<>();
        List<FrontendRoute> routes = new ArrayList<>();
        List<ComponentNode> components = new ArrayList<>();
        if (directoryPath == null || directoryPath.isBlank()) {
            return new ParseResult(apiClients, routes, components);
        }
        Path root = Path.of(directoryPath);
        if (!Files.isDirectory(root)) {
            log.debug("[FrontendAstParser] 前端目录不存在: {}", directoryPath);
            return new ParseResult(apiClients, routes, components);
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk
                .filter(Files::isRegularFile)
                .filter(p -> {
                    // 排除 node_modules / dist / .vite / .git 等目录，避免扫描海量第三方依赖与构建产物
                    Path rel = root.relativize(p);
                    for (Path seg : rel) {
                        String s = seg.toString();
                        if (s.equals("node_modules") || s.equals("dist")
                                || s.equals(".vite") || s.equals(".git")
                                || s.equals("build") || s.equals("out")) {
                            return false;
                        }
                    }
                    String name = p.getFileName().toString();
                    return name.endsWith(".ts") || name.endsWith(".tsx") || name.endsWith(".js")
                            || name.endsWith(".jsx") || name.endsWith(".vue");
                })
                .toList();
            List<String> sourceFiles = files.stream()
                    .map(f -> root.relativize(f).toString().replace('\\', '/'))
                    .toList();
            TsConstantResolver resolver = new TsConstantResolver(root, sourceFiles);
            for (Path file : files) {
                String source;
                try {
                    source = Files.readString(file, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    log.warn("[FrontendAstParser] 读取文件失败: {}", file, e);
                    continue;
                }
                String sourceFile = root.relativize(file).toString().replace('\\', '/');
                ParseResult r = parseSource(source, projectPath, sourceFile, resolver);
                apiClients.addAll(r.apiClients());
                routes.addAll(r.frontendRoutes());
                components.addAll(r.components());
            }
        } catch (IOException e) {
            log.warn("[FrontendAstParser] 遍历目录失败: {}", directoryPath, e);
        }
        return new ParseResult(apiClients, routes, components);
    }
}
