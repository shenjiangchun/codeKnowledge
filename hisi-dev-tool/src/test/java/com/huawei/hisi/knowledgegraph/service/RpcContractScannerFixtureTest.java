package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 用 test-projects/xservice-demo 的四个夹具仓验证「机机接口契约 + 出站调用」的识别。
 * 夹具不在仓库里时整类跳过（CI 环境没有 test-projects）。
 *
 * <p>求解器覆盖四个夹具的源码根，模拟「全部项目都建过图」的状态——
 * order-service 的 Feign 客户端继承的 UserApi 在 shared-api 项目里，这正是跨项目共享 API 的场景。
 */
@DisplayName("跨服务：契约与出站调用扫描（真实夹具）")
class RpcContractScannerFixtureTest {

    static final Path DEMO = Path.of("C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects/xservice-demo");
    static final List<String> PROJECTS = List.of("shared-api", "user-service", "pay-service", "order-service");

    @BeforeAll
    static void requireFixture() {
        assumeTrue(Files.isDirectory(DEMO.resolve("order-service")), "夹具 test-projects/xservice-demo 不存在，跳过");
    }

    private static CombinedTypeSolver solver() {
        CombinedTypeSolver s = new CombinedTypeSolver();
        s.add(new ReflectionTypeSolver());
        for (String p : PROJECTS) {
            s.add(new JavaParserTypeSolver(DEMO.resolve(p + "/src/main/java")));
        }
        return s;
    }

    private static JavaParser parser(CombinedTypeSolver solver) {
        return new JavaParser(new ParserConfiguration().setSymbolResolver(new JavaSymbolSolver(solver)));
    }

    private static final BiFunction<String, MethodDeclaration, String> NODE_ID =
            (cls, m) -> "P:" + cls + "." + m.getNameAsString();

    private record Loaded(CompilationUnit cu, String project, String file) {
    }

    private List<Loaded> loadAll(JavaParser parser) throws IOException {
        List<Loaded> out = new java.util.ArrayList<>();
        for (String p : PROJECTS) {
            try (Stream<Path> files = Files.walk(DEMO.resolve(p + "/src/main/java"))) {
                for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                    parser.parse(f).getResult().ifPresent(cu -> out.add(new Loaded(cu, p, f.getFileName().toString())));
                }
            }
        }
        return out;
    }

    @Test
    @DisplayName("提供方契约：user-service 暴露 UserApi 两个方法；pay-service 暴露 PayApi 两个方法（含 version/group）")
    void providerContracts() throws IOException {
        CombinedTypeSolver solver = solver();
        RpcContractScanner scanner = new RpcContractScanner();
        scanner.bind(solver, NODE_ID, "P");
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        List<Loaded> units = loadAll(parser(solver));
        for (Loaded u : units) {
            scanner.collectContracts(u.cu(), u.project(), u.file(), index);
        }

        // Dubbo：类级 @DubboService 的实现类 → 接口 com.demo.pay.api.PayApi 的两个方法
        assertTrue(index.bySignature.containsKey("com.demo.pay.api.PayApi.charge(java.lang.String,java.math.BigDecimal)"),
                "PayApi.charge 应按「接口全限定名.方法(参数类型全限定名)」登记：" + index.bySignature.keySet());
        RpcFacts.RpcContract charge = index.bySignature.get("com.demo.pay.api.PayApi.charge(java.lang.String,java.math.BigDecimal)");
        assertEquals("DUBBO", charge.getProtocol());
        assertEquals("1.0", charge.getVersion());
        assertEquals("pay", charge.getGroup());
        assertNotNull(charge.getMethodNodeId(), "契约要能跳回提供方方法节点");

        // Feign：两个 @FeignClient 接口（UserClient、StockClient）
        assertEquals("FEIGN", index.interfaceProtocol.get("com.demo.order.feign.UserClient"));
        assertEquals("FEIGN", index.interfaceProtocol.get("com.demo.order.feign.StockClient"));
        assertEquals("user-service", index.feignServiceName.get("com.demo.order.feign.UserClient"));
    }

    @Test
    @DisplayName("出站调用：OrderService 里 5 处调用全部识别（Feign 继承 / Feign 自声明 / Dubbo / RestTemplate / Kafka）")
    void outboundCallsOfOrderService() throws IOException {
        CombinedTypeSolver solver = solver();
        RpcContractScanner scanner = new RpcContractScanner();
        scanner.bind(solver, NODE_ID, "P");
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        List<Loaded> units = loadAll(parser(solver));
        for (Loaded u : units) {
            scanner.collectContracts(u.cu(), u.project(), u.file(), index);
        }
        for (Loaded u : units) {
            scanner.collectInheritedFeignContracts(u.cu(), u.project(), u.file(), index);
        }

        List<RpcFacts.OutboundCall> calls = new java.util.ArrayList<>();
        for (Loaded u : units) {
            calls.addAll(scanner.scanOutbound(u.cu(), u.project(), NODE_ID, index));
        }

        // order-service 的 OrderService.placeOrder 里恰好 5 处出站调用
        List<RpcFacts.OutboundCall> place = calls.stream()
                .filter(c -> "OrderService".equals(c.getCallerClassName().substring(c.getCallerClassName().lastIndexOf('.') + 1))
                        && "placeOrder".equals(c.getCallerMethodName()))
                .toList();
        assertEquals(5, place.size(), "placeOrder 应识别出 5 处出站调用，实际：" + describe(place));

        // 1) Feign 继承共享 API：目标接口是父接口 UserApi（契约类型按声明所在接口解析）
        RpcFacts.OutboundCall getUser = pick(place, "getUser");
        assertEquals("FEIGN", getUser.getProtocol());
        assertEquals("com.demo.api.UserApi", getUser.getTargetInterface(),
                "Feign 客户端继承共享 API 时，契约接口应是父接口的全限定名");
        assertEquals("java.lang.Long", getUser.getParamTypes());
        assertEquals("user-service", getUser.getTargetServiceName());
        assertEquals("GET", getUser.getHttpMethod());
        assertEquals("/users/{}", getUser.getPath(), "映射路径在父接口 UserApi 上，应被继承");

        // 2) Feign 自声明：接口是消费方自己的 StockClient，带 path 前缀
        RpcFacts.OutboundCall deduct = pick(place, "deduct");
        assertEquals("FEIGN", deduct.getProtocol());
        assertEquals("com.demo.order.feign.StockClient", deduct.getTargetInterface());
        assertEquals("POST", deduct.getHttpMethod());
        assertEquals("/stock/deduct", deduct.getPath());
        assertEquals("user-service", deduct.getTargetServiceName());

        // 3) Dubbo：@DubboReference 字段，接口 + version + group
        RpcFacts.OutboundCall charge = pick(place, "charge");
        assertEquals("DUBBO", charge.getProtocol());
        assertEquals("com.demo.pay.api.PayApi", charge.getTargetInterface());
        assertEquals("1.0", charge.getVersion());
        assertEquals("pay", charge.getGroup());
        assertEquals("java.lang.String,java.math.BigDecimal", charge.getParamTypes());

        // 4) RestTemplate：主机名 → 目标服务名；字符串拼接 → 路径模板
        RpcFacts.OutboundCall rest = pick(place, "getForObject");
        assertEquals("HTTP", rest.getProtocol());
        assertEquals("user-service", rest.getTargetServiceName());
        assertEquals("GET", rest.getHttpMethod());
        assertEquals("/uc/users/{}", rest.getPath());

        // 5) Kafka：topic 精确
        RpcFacts.OutboundCall kafka = pick(place, "send");
        assertEquals("MQ", kafka.getProtocol());
        assertEquals("order-events", kafka.getTopic());

        // 负向：user-service 自己的 Controller 里不该有任何出站调用
        assertTrue(calls.stream().noneMatch(c -> c.getProjectPath().equals("user-service")),
                "user-service 是纯提供方，不应有出站调用：" + describe(calls));
    }

    @Test
    @DisplayName("服务清单：spring.application.name 与 context-path 从 application.yml 读出；无配置时回退目录名")
    void serviceManifest() {
        ServiceManifestResolver resolver = new ServiceManifestResolver();
        ServiceManifestResolver.ServiceManifest user = resolver.resolve(DEMO.resolve("user-service"));
        assertEquals("user-service", user.getServiceName());
        assertEquals("/uc", user.getContextPath());
        assertEquals("manifest", user.getSource());

        ServiceManifestResolver.ServiceManifest pay = resolver.resolve(DEMO.resolve("pay-service"));
        assertEquals("pay-service", pay.getServiceName());
        assertEquals("", pay.getContextPath());

        ServiceManifestResolver.ServiceManifest api = resolver.resolve(DEMO.resolve("shared-api"));
        assertEquals("shared-api", api.getServiceName(), "没有 spring.application.name 时回退目录名");
        assertEquals("dirname", api.getSource());
    }

    private static RpcFacts.OutboundCall pick(List<RpcFacts.OutboundCall> calls, String method) {
        return calls.stream().filter(c -> method.equals(c.getTargetMethod())).findFirst()
                .orElseThrow(() -> new AssertionError("缺少对 " + method + " 的出站调用，实际：" + describe(calls)));
    }

    private static String describe(List<RpcFacts.OutboundCall> calls) {
        return calls.stream().map(c -> c.getProtocol() + " " + c.getTargetInterface() + "." + c.getTargetMethod()
                + " @" + c.getCallerClassName() + "." + c.getCallerMethodName() + ":" + c.getCallLine()).toList().toString();
    }
}
