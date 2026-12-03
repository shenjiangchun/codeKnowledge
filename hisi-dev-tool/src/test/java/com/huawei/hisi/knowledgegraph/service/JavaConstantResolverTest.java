package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 编译期字符串常量解析：映射注解里的常量引用要算成真实路径。
 * 覆盖：跨类 FieldAccess、静态导入、嵌套类、同文件常量 + 拼接、数组多路径、求不出回退为空。
 */
@DisplayName("常量解析：映射注解的 URI 常量引用")
class JavaConstantResolverTest {

    @BeforeEach
    void clearRegistry() {
        RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.clear();
        RpcContractScanner.ContractIndex.GLOBAL_UNITS.clear();
        JavaConstantResolver.setExternalDeclarationLoader(null);
    }

    private static void register(CompilationUnit cu) {
        for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.put(RpcContractScanner.qualifiedName(cu, c), c);
            RpcContractScanner.ContractIndex.GLOBAL_UNITS.put(RpcContractScanner.qualifiedName(cu, c), cu);
        }
    }

    private static String firstMappingPath(CompilationUnit cu, String methodName) {
        for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            if (!m.getNameAsString().equals(methodName)) continue;
            for (AnnotationExpr a : m.getAnnotations()) {
                if (!a.getNameAsString().endsWith("Mapping")) continue;
                List<String> values = JavaConstantResolver.resolveAnnotationPaths(a);
                return values.isEmpty() ? null : values.get(0);
            }
        }
        throw new AssertionError("method not found: " + methodName);
    }

    private static String classMappingPath(CompilationUnit cu) {
        for (AnnotationExpr a : cu.findFirst(ClassOrInterfaceDeclaration.class).get().getAnnotations()) {
            if (a.getNameAsString().equals("RequestMapping")) {
                List<String> values = JavaConstantResolver.resolveAnnotationPaths(a);
                return values.isEmpty() ? null : values.get(0);
            }
        }
        return null;
    }

    private static final String CONSTANTS = """
            package com.demo.constants;

            public final class Routes {
                public static final String USER_LIST = "/api/route/users";
                public static final String[] USER_MULTI = {"/api/route/users/a", "/api/route/users/b"};
                private Routes() {}
            }

            public final class UrlPrefix {
                public static final String API = "/api/prefix";
                public static final class Nested {
                    public static final String DEEP = "/nested";
                }
                private UrlPrefix() {}
            }

            public final class StaticRoutes {
                public static final String ORDER = "/api/static/orders";
                private StaticRoutes() {}
            }
            """;

    private static final String CONTROLLER = """
            package com.demo.constant;

            import com.demo.constants.Routes;
            import com.demo.constants.UrlPrefix;
            import static com.demo.constants.StaticRoutes.ORDER;
            import org.springframework.web.bind.annotation.*;

            @RestController
            @RequestMapping(UrlPrefix.API)
            public class ConstantController {

                @GetMapping(Routes.USER_LIST)
                public String userList() { return "ok"; }

                @GetMapping(Routes.USER_MULTI)
                public String userMulti() { return "ok"; }

                @GetMapping(ORDER)
                public String orders() { return "ok"; }

                @GetMapping(UrlPrefix.Nested.DEEP)
                public String nested() { return "ok"; }

                private static final String LOCAL = "/local";

                @GetMapping(LOCAL + "/detail")
                public String localDetail() { return "ok"; }

                @GetMapping(NOT_DEFINED_ANYWHERE)
                public String broken() { return "ok"; }
            }
            """;

    @Test
    @DisplayName("跨类 / 静态导入 / 嵌套类 / 同文件拼接 / 数组全部解析；求不出返回空")
    void resolvesAllConstantForms() {
        CompilationUnit constantsCu = StaticJavaParser.parse(CONSTANTS);
        register(constantsCu);
        CompilationUnit cu = StaticJavaParser.parse(CONTROLLER);

        assertEquals("/api/prefix", classMappingPath(cu), "类级 @RequestMapping(UrlPrefix.API) 要解出真实前缀");
        assertEquals("/api/route/users", firstMappingPath(cu, "userList"));
        assertEquals("/api/static/orders", firstMappingPath(cu, "orders"), "静态导入的裸名要能对回常量类");
        assertEquals("/nested", firstMappingPath(cu, "nested"), "嵌套类 Outer.Inner.CONST 要能解析");
        assertEquals("/local/detail", firstMappingPath(cu, "localDetail"), "同文件常量 + 拼接");

        // 数组常量 → 两个真实路径
        for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            if (!m.getNameAsString().equals("userMulti")) continue;
            for (AnnotationExpr a : m.getAnnotations()) {
                if (!a.getNameAsString().endsWith("Mapping")) continue;
                assertEquals(List.of("/api/route/users/a", "/api/route/users/b"),
                        JavaConstantResolver.resolveAnnotationPaths(a), "数组常量要展开成多个路径");
            }
        }

        // 求不出（裸名在任何类里都没有定义）→ 空列表，调用方按原样文本回退
        assertEquals(null, firstMappingPath(cu, "broken"));
    }

    @Test
    @DisplayName("常量引用常量（链式）与常量循环引用（非法 Java，防死循环）")
    void chainedAndCyclicConstants() {
        CompilationUnit cu = StaticJavaParser.parse("""
                package com.demo;
                public class Chain {
                    public static final String A = "/a";
                    public static final String B = A + "/b";
                    public static final String C = B;
                    public static final String X = Y;
                    public static final String Y = X;
                }
                """);
        register(cu);

        assertEquals("/a/b", resolveField(cu, "C"));
        assertEquals(null, resolveField(cu, "X"), "循环引用要安全返回 null，不死循环");
    }

    @Test
    @DisplayName("@FeignClient(name/value/path) 常量引用、通配导入、全限定名、继承常量与跨仓外部加载")
    void resolvesFeignConstantsAndCrossRepoLoader() {
        CompilationUnit baseConsts = StaticJavaParser.parse("""
                package com.demo.cpm.constant;
                public interface BaseCpmConstants {
                    String BASE_PATH = "/cpm";
                }
                """);
        CompilationUnit cpmConsts = StaticJavaParser.parse("""
                package com.demo.cpm.constant;
                public final class CpmConstants implements BaseCpmConstants {
                    public static final String CPM_SERVICE_NAME = "cpm-service";
                    public static final String CPM_CONTEXT_PATH = BASE_PATH + "/v1";
                    public static final String PLACEHOLDER_SVC = "${hidop.application.name:hibi-framework}";
                }
                """);
        register(baseConsts);

        // 模拟 CpmConstants 在另一个仓库（不在 GLOBAL_DECLARATIONS，通过 externalDeclarationLoader 现场加载）
        ClassOrInterfaceDeclaration externalDecl = cpmConsts.findFirst(ClassOrInterfaceDeclaration.class).orElseThrow();
        JavaConstantResolver.setExternalDeclarationLoader(fqn ->
                "com.demo.cpm.constant.CpmConstants".equals(fqn) ? externalDecl : null);

        CompilationUnit feignCu = StaticJavaParser.parse("""
                package com.demo.order.client;
                import com.demo.cpm.constant.*;
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;

                @FeignClient(name = CpmConstants.CPM_SERVICE_NAME, path = CpmConstants.CPM_CONTEXT_PATH)
                public interface FileClient {
                    @GetMapping("/files/{id}")
                    String getFile(Long id);
                }

                @FeignClient(value = "user-service", path = com.demo.cpm.constant.CpmConstants.BASE_PATH)
                public interface ValueAndPathClient {
                    @GetMapping("/u")
                    String get();
                }

                @FeignClient(name = CpmConstants.PLACEHOLDER_SVC)
                public interface PlaceholderClient {
                    @GetMapping("/p")
                    String ping();
                }
                """);

        List<ClassOrInterfaceDeclaration> decls = feignCu.findAll(ClassOrInterfaceDeclaration.class);
        AnnotationExpr fileFeign = decls.get(0).getAnnotationByName("FeignClient").orElseThrow();
        assertEquals("cpm-service", JavaConstantResolver.resolveAnnotationString(fileFeign, "name", "value"));
        assertEquals("/cpm/v1", JavaConstantResolver.resolveAnnotationString(fileFeign, "path"));

        // value="user-service" 不得污染 path 属性的解析结果
        AnnotationExpr vpFeign = decls.get(1).getAnnotationByName("FeignClient").orElseThrow();
        assertEquals("user-service", JavaConstantResolver.resolveAnnotationString(vpFeign, "name", "value"));
        assertEquals("/cpm", JavaConstantResolver.resolveAnnotationString(vpFeign, "path"));

        // 常量值是占位符 ${hidop.application.name:hibi-framework} → resolveFeignServiceName 展开默认值
        AnnotationExpr phFeign = decls.get(2).getAnnotationByName("FeignClient").orElseThrow();
        assertEquals("hibi-framework", RpcContractScanner.resolveFeignServiceName(phFeign));
    }

    @Test
    @DisplayName("RpcContractScanner：Feign 接口早于常量类扫描时仍能解出真实服务名与路径，跨服务匹配命中 INFERRED")
    void feignConstantResolvesRegardlessOfScanOrderAndMatchesProvider() {
        CompilationUnit clientCu = StaticJavaParser.parse("""
                package com.demo.rms.client;
                import com.demo.rms.constant.Rms2Contants;
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.PostMapping;

                @FeignClient(name = Rms2Contants.RMS2_SVC_ID, path = Rms2Contants.RMS2_PREFIX)
                public interface RmsClient {
                    @PostMapping("/records/query")
                    String query();
                }
                """);
        CompilationUnit callerCu = StaticJavaParser.parse("""
                package com.demo.app;
                import com.demo.rms.client.RmsClient;
                public class AppService {
                    private RmsClient rmsClient;
                    public void run() {
                        rmsClient.query();
                    }
                }
                """);
        CompilationUnit constCu = StaticJavaParser.parse("""
                package com.demo.rms.constant;
                public final class Rms2Contants {
                    public static final String RMS2_SVC_ID = "rms2-service";
                    public static final String RMS2_PREFIX = "/rms2";
                }
                """);

        RpcContractScanner scanner = new RpcContractScanner();
        scanner.bind(null, (cls, m) -> "app:" + cls + "." + m.getNameAsString(), "/app");
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();

        // 故意先扫 clientCu，后扫 constCu（模拟增量构建/任意文件顺序）
        scanner.collectContracts(clientCu, "/app", "RmsClient.java", index);
        scanner.collectContracts(callerCu, "/app", "AppService.java", index);
        scanner.collectContracts(constCu, "/app", "Rms2Contants.java", index);

        // 阶段一收尾重解后，feignServiceName 必须是真实服务名而非常量名
        scanner.collectInheritedFeignContracts(clientCu, "/app", "RmsClient.java", index);
        assertEquals("rms2-service", index.feignServiceName.get("com.demo.rms.client.RmsClient"));

        List<RpcFacts.OutboundCall> outbounds = scanner.scanOutbound(
                callerCu, "/app", (cls, m) -> "app:" + cls + "." + m.getNameAsString(), index);
        assertEquals(1, outbounds.size());
        RpcFacts.OutboundCall ob = outbounds.get(0);
        assertEquals("rms2-service", ob.getTargetServiceName());
        assertEquals("POST", ob.getHttpMethod());
        assertEquals("/rms2/records/query", ob.getPath());

        // 送进 CrossServiceMatcher：按真实服务名 + 动词 + 路径命中 INFERRED（不再 UNRESOLVED）
        java.util.Map<String, Object> obMap = new java.util.HashMap<>();
        obMap.put("callerMethodNodeId", ob.getCallerMethodNodeId());
        obMap.put("projectPath", "/app");
        obMap.put("protocol", ob.getProtocol());
        obMap.put("targetInterface", ob.getTargetInterface());
        obMap.put("targetMethod", ob.getTargetMethod());
        obMap.put("targetServiceName", ob.getTargetServiceName());
        obMap.put("httpMethod", ob.getHttpMethod());
        obMap.put("path", ob.getPath());
        obMap.put("callLine", ob.getCallLine());

        var provider = new com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.Endpoint(
                "/rms2", "rms2-service", "HTTP", "/rms2:HTTP_query", "/rms2:RmsController.query.1",
                "POST", "/rms2/records/query", "", "", "", null);
        var outcome = com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.matchWithOutcome(
                List.of(obMap), List.of(provider), java.util.Map.of("/rms2", "rms2-service"));
        assertEquals(1, outcome.matches().size());
        assertEquals(com.huawei.hisi.knowledgegraph.link.CrossServiceMatcher.INFERRED, outcome.matches().get(0).confidence());
        assertEquals("rms2-service", outcome.matches().get(0).targetService());
    }

    private static String resolveField(CompilationUnit cu, String fieldName) {
        // 裸名解析走同文件查找：NameExpr 构造即可，不依赖 parse API
        return JavaConstantResolver.resolve(new com.github.javaparser.ast.expr.NameExpr(fieldName), cu, new java.util.HashSet<>());
    }
}
