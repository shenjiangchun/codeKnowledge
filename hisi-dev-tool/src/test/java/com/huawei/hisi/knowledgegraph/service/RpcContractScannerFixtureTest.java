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
import java.util.Map;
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
 * <p>夹具根目录默认是 {@code ../test-projects}（相对模块目录）；在模块目录之外跑时用
 * {@code -Dhisi.fixture.root=<test-projects 的绝对路径>} 指定。
 *
 * <p>求解器覆盖四个夹具的源码根，模拟「全部项目都建过图」的状态——
 * order-service 的 Feign 客户端继承的 UserApi 在 shared-api 项目里，这正是跨项目共享 API 的场景。
 */
@DisplayName("跨服务：契约与出站调用扫描（真实夹具）")
class RpcContractScannerFixtureTest {

    static final Path DEMO = Path.of(System.getProperty("hisi.fixture.root", "../test-projects"), "xservice-demo");
    static final List<String> PROJECTS = List.of("shared-api", "user-service", "pay-service", "order-service",
            "grpc-server", "grpc-client", "eureka-server", "eureka-svc-a", "eureka-svc-b");

    @BeforeAll
    static void requireFixture() {
        assumeTrue(Files.isDirectory(DEMO.resolve("order-service"))
                && Files.isDirectory(DEMO.resolve("grpc-server")), "夹具 test-projects/xservice-demo 不存在，跳过");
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
    @DisplayName("实现共享 API 的 Controller：@GetMapping 在父接口 UserApi 上，也要生成 HTTP 入口")
    void inheritedHttpEntries() throws IOException {
        CombinedTypeSolver solver = solver();
        RpcContractScanner scanner = new RpcContractScanner();
        scanner.bind(solver, NODE_ID, "P");
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        List<Loaded> units = loadAll(parser(solver));
        for (Loaded u : units) scanner.collectContracts(u.cu(), u.project(), u.file(), index);
        for (Loaded u : units) scanner.collectInheritedFeignContracts(u.cu(), u.project(), u.file(), index);

        List<com.huawei.hisi.neo4j.model.EntryPointNode> entries = new java.util.ArrayList<>();
        for (Loaded u : units) {
            // 父接口 UserApi 在 shared-api 项目里；提供方是 user-service，按其自身路径解析
            entries.addAll(scanner.inheritedHttpEntries(u.cu(), u.project(), u.file(), NODE_ID, index));
        }

        List<com.huawei.hisi.neo4j.model.EntryPointNode> user = entries.stream()
                .filter(e -> e.getEntryId().contains("com.demo.user.UserController.")).toList();
        assertEquals(2, user.size(), "UserController 实现 UserApi 的两个方法都应有 HTTP 入口：" + describeEntries(entries));
        // entryKey 保留源码里的 {id}；匹配用的归一化路径（/users/{}）由 CrossServiceFactService.annotateEntryPoints 落到 path 属性
        assertTrue(user.stream().anyMatch(e -> "GET /users/{id}".equals(e.getEntryKey())), "getUser 的路径来自父接口的 @GetMapping："
                + describeEntries(entries));
        assertTrue(user.stream().anyMatch(e -> "GET /users/search".equals(e.getEntryKey())));
        // 自己声明映射的普通 Controller 不走这条路（由主流程的 createEntryPoints 生成），PayController 不该重复出现
        assertTrue(entries.stream().noneMatch(e -> e.getEntryId().contains("PayController")), "自己有映射注解的方法不重复生成");
    }

    @Test
    @DisplayName("URL / topic 不是字面量：@Value 默认值、常量、局部变量、拼接、WebClient / RestClient 链式调用都能识别；localhost 与纯配置项不登记")
    void variableUrlsAndFluentClients() throws IOException {
        CombinedTypeSolver solver = solver();
        RpcContractScanner scanner = new RpcContractScanner();
        scanner.bind(solver, NODE_ID, "P");
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        List<Loaded> units = loadAll(parser(solver));
        for (Loaded u : units) scanner.collectContracts(u.cu(), u.project(), u.file(), index);
        for (Loaded u : units) scanner.collectInheritedFeignContracts(u.cu(), u.project(), u.file(), index);
        List<RpcFacts.OutboundCall> calls = new java.util.ArrayList<>();
        for (Loaded u : units) calls.addAll(scanner.scanOutbound(u.cu(), u.project(), NODE_ID, index));

        List<RpcFacts.OutboundCall> inv = calls.stream()
                .filter(c -> "InventoryClient".equals(c.getCallerClassName().substring(c.getCallerClassName().lastIndexOf('.') + 1)))
                .toList();
        // queryStock 3 处 + release 2 处；localCalls 的两处（localhost、纯配置项）不登记
        assertEquals(5, inv.size(), "InventoryClient 应识别出 5 处出站调用：" + describe(inv));
        assertTrue(inv.stream().allMatch(c -> "order-service".equals(c.getProjectPath())));
        assertTrue(inv.stream().noneMatch(c -> "localCalls".equals(c.getCallerMethodName())),
                "localhost 与纯配置项不是跨服务调用：" + describe(inv));

        // @Value 默认值 + 字面量路径 + 路径变量
        RpcFacts.OutboundCall byBase = inv.stream().filter(c -> "/stock/{}".equals(c.getPath())).findFirst().orElseThrow();
        assertEquals("HTTP", byBase.getProtocol());
        assertEquals("inventory-service", byBase.getTargetServiceName(), "主机名取自 @Value 的默认值");
        assertEquals("GET", byBase.getHttpMethod());
        // 局部变量的完整 URL（带端口）
        RpcFacts.OutboundCall byLocal = inv.stream().filter(c -> "/stock/all".equals(c.getPath())).findFirst().orElseThrow();
        assertEquals("inventory-service", byLocal.getTargetServiceName(), "端口不算服务名的一部分");
        assertEquals("GET", byLocal.getHttpMethod());
        // WebClient 链：动词在 .post()，路径在 .uri()，baseUrl 在 create()
        RpcFacts.OutboundCall webClient = inv.stream().filter(c -> "/reserve/{}".equals(c.getPath())).findFirst().orElseThrow();
        assertEquals("HTTP", webClient.getProtocol());
        assertEquals("POST", webClient.getHttpMethod());
        assertEquals("inventory-service", webClient.getTargetServiceName());
        // RestClient 链：动词在 .method(HttpMethod.X)，baseUrl 在 builder().baseUrl()
        RpcFacts.OutboundCall restClient = inv.stream().filter(c -> "/api/reserve/{}".equals(c.getPath())).findFirst().orElseThrow();
        assertEquals("DELETE", restClient.getHttpMethod());
        assertEquals("inventory-service", restClient.getTargetServiceName());
        // topic 是常量
        RpcFacts.OutboundCall kafka = inv.stream().filter(c -> "MQ".equals(c.getProtocol())).findFirst().orElseThrow();
        assertEquals("stock-reserve-events", kafka.getTopic());
    }

    @Test
    @DisplayName("gRPC / OkHttp / Java HttpClient / 配置 URL / Eureka 服务发现：demo 仓逐场景识别（含负向）")
    void grpcHttpClientAndDiscoveryScenarios() throws IOException {
        CombinedTypeSolver solver = solver();
        RpcContractScanner scanner = new RpcContractScanner();
        // 与真机建图一致：@Value 无默认值时对回项目自己的配置
        Map<String, Map<String, String>> configs = new java.util.HashMap<>();
        for (String p : List.of("grpc-client", "eureka-svc-a")) {
            configs.put(p, new ServiceManifestResolver().resolve(DEMO.resolve(p)).getFlatProperties());
        }
        scanner.bind(solver, NODE_ID, "P", null,
                key -> configs.values().stream().map(m -> m.get(key.toLowerCase(java.util.Locale.ROOT)))
                        .filter(java.util.Objects::nonNull).findFirst().orElse(null));
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        List<Loaded> units = loadAll(parser(solver));
        for (Loaded u : units) scanner.collectContracts(u.cu(), u.project(), u.file(), index);
        for (Loaded u : units) scanner.collectInheritedFeignContracts(u.cu(), u.project(), u.file(), index);
        List<RpcFacts.OutboundCall> calls = new java.util.ArrayList<>();
        for (Loaded u : units) calls.addAll(scanner.scanOutbound(u.cu(), u.project(), NODE_ID, index));

        // ── 提供方契约：ImplBase 的两个方法各一条，StreamObserver 参数剥掉，同包类型全限定 ──
        assertTrue(index.bySignature.containsKey("com.demo.grpc.GreeterGrpc.sayHello(com.demo.grpc.HelloRequest)"),
                "一元 RPC 的实现签名要剥掉尾随 StreamObserver，且同包类型要全限定：" + index.bySignature.keySet());
        assertTrue(index.bySignature.containsKey("com.demo.grpc.GreeterGrpc.sayHelloAgain(com.demo.grpc.HelloRequest)"));
        RpcFacts.RpcContract hello = index.bySignature.get("com.demo.grpc.GreeterGrpc.sayHello(com.demo.grpc.HelloRequest)");
        assertEquals("GRPC", hello.getProtocol());
        assertEquals("com.demo.grpc.GreeterGrpc", hello.getInterfaceName());
        assertNotNull(hello.getMethodNodeId());

        // ── 消费方出站 ──
        List<RpcFacts.OutboundCall> gc = calls.stream().filter(c -> "grpc-client".equals(c.getProjectPath())).toList();
        assertEquals(5, gc.size(), "greeter-client 应识别 5 处出站调用：" + describe(gc));

        RpcFacts.OutboundCall grpcSay = gc.stream().filter(c -> "GRPC".equals(c.getProtocol()) && "sayHello".equals(c.getTargetMethod()))
                .findFirst().orElseThrow();
        assertEquals("com.demo.grpc.GreeterGrpc", grpcSay.getTargetInterface());
        assertEquals("com.demo.grpc.HelloRequest", grpcSay.getParamTypes());
        assertEquals(2, gc.stream().filter(c -> "GRPC".equals(c.getProtocol())).count(), "sayHello / sayHelloAgain 各一条");

        RpcFacts.OutboundCall okHttp = gc.stream().filter(c -> "/ping".equals(c.getPath()) && "newCall".equals(c.getTargetMethod()))
                .findFirst().orElseThrow();
        assertEquals("HTTP", okHttp.getProtocol());
        assertEquals("GET", okHttp.getHttpMethod(), "动词取自 Request.Builder.get()");
        assertEquals("greeter-server", okHttp.getTargetServiceName());

        RpcFacts.OutboundCall javaHttp = gc.stream().filter(c -> "/status".equals(c.getPath())).findFirst().orElseThrow();
        assertEquals("HTTP", javaHttp.getProtocol());
        assertEquals("GET", javaHttp.getHttpMethod(), "动词取自 HttpRequest Builder 的 .GET()");
        assertEquals("greeter-server", javaHttp.getTargetServiceName());

        RpcFacts.OutboundCall configUrl = gc.stream().filter(c -> "/ping".equals(c.getPath()) && "getForObject".equals(c.getTargetMethod()))
                .findFirst().orElseThrow();
        assertEquals("greeter-server", configUrl.getTargetServiceName(), "@Value(\"${greeter-server.url}\") 要能对回项目自己的 application.yml");
        // 负向：只存在配置中心里的 URL 不登记（不落「目标未知」的占位边制造噪音）
        assertTrue(gc.stream().noneMatch(c -> "callConfigCenterUrl".equals(c.getCallerMethodName())),
                "纯配置中心的 URL 静态分析看不到，不该登记：" + describe(gc));

        // ── Eureka 消费方 ──
        List<RpcFacts.OutboundCall> a = calls.stream().filter(c -> "eureka-svc-a".equals(c.getProjectPath())).toList();
        assertEquals(3, a.size(), "svc-a 应识别 3 处出站调用：" + describe(a));
        RpcFacts.OutboundCall feign = a.stream().filter(c -> "FEIGN".equals(c.getProtocol())).findFirst().orElseThrow();
        assertEquals("svc-b", feign.getTargetServiceName());
        assertEquals("GET", feign.getHttpMethod());
        assertEquals("/greet", feign.getPath());
        RpcFacts.OutboundCall lb = a.stream().filter(c -> "byLoadBalanced".equals(c.getCallerMethodName())).findFirst().orElseThrow();
        assertEquals("svc-b", lb.getTargetServiceName());
        assertEquals("/items/{}", lb.getPath());
        RpcFacts.OutboundCall discovery = a.stream().filter(c -> "byDiscovery".equals(c.getCallerMethodName())).findFirst().orElseThrow();
        assertEquals("svc-b", discovery.getTargetServiceName(), "DiscoveryClient.getInstances(\"svc-b\") 的字面量是静态信号");
        assertEquals("/items/{}", discovery.getPath());
        assertTrue(discovery.getEvidence().startsWith("discovery:getInstances(svc-b)"), discovery.getEvidence());
    }

    @Test
    @DisplayName("依赖 jar 里的 Feign 客户端（声明在别的仓）：消费方扫描时按定位器读源文件识别为 FEIGN，契约类型上溯到父接口 UserApi")
    void externalJarFeignClientRecognized() throws IOException {
        // 消费方项目里只有自己的源码：求解器不含 shared-client/user-api，TeamClient 解析不出——模拟依赖 jar 不在符号求解器里
        CombinedTypeSolver solver = new CombinedTypeSolver();
        solver.add(new ReflectionTypeSolver());
        solver.add(new JavaParserTypeSolver(DEMO.resolve("client-consumer/src/main/java")));
        RpcContractScanner scanner = new RpcContractScanner();
        // 生产环境的定位器：声明在别的项目里，从图谱查 filePath 后现场解析（这里直接给夹具里的源文件）
        scanner.bind(solver, NODE_ID, "client-consumer", fqn -> sourceOf(DEMO, fqn));
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        // 别的测试方法可能把 TeamClient 登记进进程级注册表：清掉，让本条用例走定位器路径
        RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.remove("com.demo.client.TeamClient");
        RpcContractScanner.ContractIndex.GLOBAL_UNITS.remove("com.demo.client.TeamClient");

        Path consumerFile = DEMO.resolve("client-consumer/src/main/java/com/demo/consumer/TeamController.java");
        CompilationUnit cu = com.github.javaparser.StaticJavaParser.parse(consumerFile);
        scanner.collectContracts(cu, "client-consumer", "TeamController.java", index);
        scanner.collectInheritedFeignContracts(cu, "client-consumer", "TeamController.java", index);
        List<RpcFacts.OutboundCall> calls = scanner.scanOutbound(cu, "client-consumer", NODE_ID, index);

        assertEquals(1, calls.size(), "jar 里的 Feign 客户端调用也要识别：" + describe(calls));
        RpcFacts.OutboundCall call = calls.get(0);
        assertEquals("FEIGN", call.getProtocol());
        assertEquals("com.demo.api.UserApi", call.getTargetInterface(), "契约类型上溯到声明方法的父接口，与提供方 Controller 实现的接口同名");
        assertEquals("user-service", call.getTargetServiceName());
        assertEquals("GET", call.getHttpMethod());
        assertEquals("/users/{}", call.getPath(), "路径 = 父接口 @RequestMapping(/users) + @GetMapping(/{id})");
        assertEquals("java.lang.Long", call.getParamTypes(), "外部声明里的参数类型也要还原成全限定名");
    }

    /** 定位别的仓里的源文件（模拟 CrossServiceFactService.locateExternalSource 按图谱找 filePath）。 */
    private static Path sourceOf(Path demo, String fqn) {
        Path rel = Path.of(fqn.replace('.', '/') + ".java");
        for (String p : List.of("shared-api", "shared-client", "user-service", "pay-service", "order-service",
                "grpc-server", "grpc-client", "eureka-server", "eureka-svc-a", "eureka-svc-b")) {
            Path candidate = demo.resolve(p).resolve("src/main/java").resolve(rel);
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }

    private static String describeEntries(List<com.huawei.hisi.neo4j.model.EntryPointNode> entries) {
        return entries.stream().map(e -> e.getEntryId() + " => " + e.getEntryKey()).toList().toString();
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
