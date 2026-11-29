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

    private static String resolveField(CompilationUnit cu, String fieldName) {
        // 裸名解析走同文件查找：NameExpr 构造即可，不依赖 parse API
        return JavaConstantResolver.resolve(new com.github.javaparser.ast.expr.NameExpr(fieldName), cu, new java.util.HashSet<>());
    }
}
