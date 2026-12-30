package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import lombok.extern.slf4j.Slf4j;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 机机接口的「契约」与「出站调用」扫描器（带符号求解）。
 *
 * <p>现成的四个桥接扫描器都是裸 {@code ParserConfiguration}，拿不到调用点接收者的声明类型，
 * 只能按方法名字符串猜。这里用与建图主路径同一个带 {@code JavaSymbolSolver} 的 parser，
 * 靠「接收者的声明类型全限定名」判定协议——这是全限定名精确匹配的来源。
 *
 * <p>两阶段：
 * <ol>
 *   <li>{@link #collectContracts}：对全部文件各调一次，登记契约接口（Feign/Dubbo/gRPC）及其方法签名；</li>
 *   <li>{@link #scanOutbound}：解析每个方法体里的调用点，接收者类型命中契约接口 → 记一条出站调用。</li>
 * </ol>
 */
@Component
@Slf4j
public class RpcContractScanner {

    public static final String PROTO_FEIGN = "FEIGN";
    public static final String PROTO_DUBBO = "DUBBO";
    public static final String PROTO_GRPC = "GRPC";
    public static final String PROTO_HTTP = "HTTP";
    public static final String PROTO_MQ = "MQ";

    private static final Set<String> HTTP_CLIENT_TYPES = Set.of(
            "org.springframework.web.client.RestTemplate", "org.springframework.web.reactive.function.client.WebClient",
            "org.springframework.web.client.RestClient", "okhttp3.OkHttpClient",
            "org.apache.http.impl.client.CloseableHttpClient", "org.apache.http.client.HttpClient",
            "java.net.http.HttpClient");
    private static final Set<String> MQ_PRODUCER_TYPES = Set.of(
            "org.springframework.kafka.core.KafkaTemplate", "org.apache.rocketmq.spring.core.RocketMQTemplate",
            "org.springframework.amqp.rabbit.core.RabbitTemplate", "org.springframework.cloud.stream.function.StreamBridge",
            "org.springframework.jms.core.JmsTemplate");
    private static final Pattern URL_AUTHORITY = Pattern.compile("^[a-z][a-z0-9+.-]*://([^/?#]+)");
    private static final Pattern PLACEHOLDER_WITH_DEFAULT = Pattern.compile("\\$\\{[^}:]+:([^}]*)}");
    /** {@code ${key}} / {@code ${key:default}}：默认值可有可无 */
    private static final Pattern PLACEHOLDER_FULL = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    /** 全项目范围的契约索引。 */
    public static class ContractIndex {
        /** 契约接口全限定名 → 协议 */
        public final Map<String, String> interfaceProtocol = new HashMap<>();
        /** Feign 接口全限定名 → 服务名（@FeignClient name/value） */
        public final Map<String, String> feignServiceName = new HashMap<>();
        /** Dubbo 接口全限定名 → version|group */
        public final Map<String, String> dubboQualifier = new HashMap<>();
        /** gRPC 实现类全限定名（任意一个，用于判断项目里有 gRPC） */
        public final Set<String> grpcImplClasses = new HashSet<>();
        /** 提供方入口契约 */
        public final List<RpcFacts.RpcContract> contracts = new ArrayList<>();
        /** 契约方法签名键集合：接口全限定名.方法名(参数类型) → 契约 */
        public final Map<String, RpcFacts.RpcContract> bySignature = new HashMap<>();
        /** Feign 接口全限定名 → 接口声明（含继承的映射注解要回查） */
        public final Map<String, ClassOrInterfaceDeclaration> feignDeclarations = new HashMap<>();
        /** 已登记契约的编译单元（父接口可能来自另一个文件） */
        public final List<CompilationUnit> units = new ArrayList<>();
        /**
         * 本轮建图的类声明注册表：类全限定名 → 声明（+ 所在编译单元）。
         *
         * <p>2026-12-30 内存泄漏修复（L1）：此前是跨轮累积的 static 注册表，只增不减——
         * 53 仓 × 每晚一轮 × 每轮全项目类声明（整棵 AST），进程存活期间永久驻留，是「多次触发
         * → 内存溢出」的主因。现在改为「每轮建图作用域」：每轮开始由 {@link #clearGlobal()} 清空，
         * 本轮内由预扫 / collectContracts / loadExternalDeclaration 重新登记；
         * 跨项目查找（共享 API 父接口）由 loadExternalDeclaration 经图谱定位源文件现场解析兜底。</p>
         */
        public static final Map<String, ClassOrInterfaceDeclaration> GLOBAL_DECLARATIONS =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** 类全限定名 → 该声明所在编译单元（补映射注解时要回查 import / 包名） */
        public static final Map<String, CompilationUnit> GLOBAL_UNITS =
                new java.util.concurrent.ConcurrentHashMap<>();

        /**
         * 每轮建图（全量/增量）开始时调用：清空跨轮类声明注册表。
         * 必须与 {@code generationSemaphore} 互斥（同一时刻只有一轮建图在跑）。
         */
        public static void clearGlobal() {
            GLOBAL_DECLARATIONS.clear();
            GLOBAL_UNITS.clear();
        }
        /** 「Feign 接口.方法名」→ 声明该方法的接口全限定名（方法在父接口上时是父接口） */
        public final Map<String, String> feignMethodOwner = new HashMap<>();
        /** Feign 接口全限定名 → 父接口全限定名 */
        public final Map<String, String> feignParents = new HashMap<>();
        /** 本项目源码里声明的类：全限定名 → 声明。不在这里的类型来自依赖（jar 或别的项目），判断「外部 Feign 客户端」用 */
        final Map<String, ClassOrInterfaceDeclaration> localDeclarations = new HashMap<>();
        /** 本项目的编译单元（按身份比较）：声明所在的单元不在其中，就说明它来自别的项目 */
        private final Set<CompilationUnit> localUnits = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        /** 接收者类型是不是外部 Feign 客户端的探测结果（全限定名 → 是否）；不是的也记住，避免每个调用点都去查一遍图谱 */
        final Map<String, Boolean> externalFeignProbe = new HashMap<>();

        void index(RpcFacts.RpcContract c) {
            contracts.add(c);
            bySignature.put(c.getRpcSignature(), c);
        }

        boolean isLocalUnit(CompilationUnit cu) {
            return cu == null || localUnits.contains(cu);
        }
    }

    // ──────────────────────────── 阶段一：契约 ────────────────────────────

    public void collectContracts(CompilationUnit cu, String projectPath, String filePath, ContractIndex index) {
        index.units.add(cu);
        index.localUnits.add(cu);
        cu.findAll(ClassOrInterfaceDeclaration.class).forEach(clazz -> {
            String fqn = qualifiedName(cu, clazz);
            index.localDeclarations.put(fqn, clazz);
            ContractIndex.GLOBAL_DECLARATIONS.put(fqn, clazz);
            ContractIndex.GLOBAL_UNITS.put(fqn, cu);

            AnnotationExpr feign = annotation(clazz, "FeignClient");
            if (clazz.isInterface() && feign != null) {
                index.interfaceProtocol.put(fqn, PROTO_FEIGN);
                index.feignServiceName.put(fqn, resolveFeignServiceName(feign));
                index.feignDeclarations.put(fqn, clazz);
                return;
            }
            AnnotationExpr dubbo = firstAnnotation(clazz, "DubboService", "RpcService");
            if (dubbo != null) {
                index.interfaceProtocol.put(fqn, PROTO_DUBBO);
                dubboContract(cu, clazz, fqn, dubbo, projectPath, filePath).forEach(c -> {
                    c.setMethodNodeId(nodeIdOf(fqn, c.getMethodName(), clazz));
                    index.index(c);
                });
                return;
            }
            if (annotation(clazz, "GrpcService") != null) {
                index.grpcImplClasses.add(fqn);
                for (RpcFacts.RpcContract gc : grpcContracts(cu, clazz, fqn, projectPath, filePath)) {
                    gc.setMethodNodeId(nodeIdOf(fqn, gc.getMethodName(), clazz));
                    index.index(gc);
                }
            }
        });
    }

    /**
     * Feign 接口自身的方法不登记成匹配目标（它是消费侧的查询来源，不是提供方契约）；
     * 但要把「Feign 接口继承了哪些 API 接口」记下来：出站调用 {@code userClient.getUser(id)} 的契约类型
     * 要上溯到声明该方法的接口 {@code com.demo.api.UserApi}，与提供方 Controller 实现的接口按同一个全限定名对上。
     */
    public void collectInheritedFeignContracts(CompilationUnit cu, String projectPath, String filePath, ContractIndex index) {
        for (String feign : List.copyOf(index.feignDeclarations.keySet())) {
            // 全部文件均已登记进 GLOBAL_DECLARATIONS 之后重新解析一次服务名，避免扫描顺序导致常量类晚于 Feign 接口出现
            indexFeignInterface(feign, index.feignDeclarations.get(feign), index);
        }
    }

    /**
     * 把一个 {@code @FeignClient} 接口登记进契约索引（本项目的与来自别的项目的共用）：
     * 协议、目标服务名、接口声明，以及「Feign 接口.方法名 → 声明该方法的接口」（方法在父接口上时是父接口）——
     * 出站调用 {@code userClient.getUser(id)} 的契约类型要上溯到声明该方法的接口 {@code com.demo.api.UserApi}，
     * 与提供方 Controller 实现的接口按同一个全限定名对上。父接口的源码不在本项目时按定位器去别的项目里读。
     */
    private void indexFeignInterface(String feign, ClassOrInterfaceDeclaration decl, ContractIndex index) {
        index.interfaceProtocol.put(feign, PROTO_FEIGN);
        index.feignDeclarations.put(feign, decl);
        AnnotationExpr feignAnn = annotation(decl, "FeignClient");
        if (feignAnn != null) {
            String resolved = resolveFeignServiceName(feignAnn);
            if (resolved != null && !resolved.isBlank()) {
                index.feignServiceName.put(feign, resolved);
            }
        }
        CompilationUnit cu = decl.findCompilationUnit().orElse(null);
        if (cu == null) return;
        // 本接口声明的方法
        decl.getMethods().forEach(m -> index.feignMethodOwner.put(feign + "." + m.getNameAsString(), feign));
        // 父接口链上声明的方法：契约类型是父接口
        for (ClassOrInterfaceType parent : decl.getExtendedTypes()) {
            String parentFqn = typeFqn(cu, parent, index);
            if (parentFqn == null) continue;
            index.feignParents.put(feign, parentFqn);
            for (MethodDeclaration m : feignMethods(parentFqn, index)) {
                index.feignMethodOwner.putIfAbsent(feign + "." + m.getNameAsString(), parentFqn);
            }
        }
    }

    /**
     * 接收者的声明类型不在本项目里（依赖 jar 里的 Feign 客户端——共享 client 模式的标准做法）时，确认它是不是
     * {@code @FeignClient} 接口：声明在提供方/契约仓里，图谱里记着它的源文件，按定位器读出来，是就登记进索引并返回 FEIGN。
     * 不是（或读不到源文件）返回 null，结果按类型缓存——一个项目里同一种客户端有成百上千个调用点。
     *
     * <p>此前这种调用点在 {@link #classify} 里被静默丢弃：契约索引里只有本项目声明的 Feign 接口，
     * jar 里的客户端对不上任何协议，真实的跨服务调用一条边都没有。
     */
    private String externalFeignProtocol(String scopeType, ContractIndex index) {
        Boolean probed = index.externalFeignProbe.get(scopeType);
        if (probed != null) return probed ? PROTO_FEIGN : null;
        boolean feign = false;
        // 本项目声明的类型在 collectContracts 里登记过：是 Feign 就已经在索引里；JDK 类型不可能是项目的 Feign 客户端
        if (!index.localDeclarations.containsKey(scopeType) && !isJdkType(scopeType)) {
            ClassOrInterfaceDeclaration decl = ContractIndex.GLOBAL_DECLARATIONS.containsKey(scopeType)
                    ? ContractIndex.GLOBAL_DECLARATIONS.get(scopeType) : loadExternalDeclaration(scopeType);
            if (decl != null && decl.isInterface() && annotation(decl, "FeignClient") != null) {
                indexFeignInterface(scopeType, decl, index);
                log.info("[XService] 外部 Feign 客户端 {} 已按别的项目里的源文件登记（来自依赖 jar）", scopeType);
                feign = true;
            }
        }
        index.externalFeignProbe.put(scopeType, feign);
        return feign ? PROTO_FEIGN : null;
    }

    private static boolean isJdkType(String fqn) {
        return fqn.startsWith("java.") || fqn.startsWith("javax.") || fqn.startsWith("jakarta.") || fqn.startsWith("sun.");
    }

    /**
     * 提供方实现类从父接口继承来的 HTTP 入口：{@code class UserController implements UserApi}，
     * {@code @GetMapping("/{id}")} 声明在 UserApi 上。现有 createEntryPoints 只看方法自己的注解，
     * 这类 Controller 在图里一个 HTTP 入口都没有。必须在全部文件登记完之后调用（父接口可能在别的文件）。
     *
     * @param nodeIdOf 与 Method 节点一致的 nodeId 计算函数
     */
    public List<com.huawei.hisi.neo4j.model.EntryPointNode> inheritedHttpEntries(
            CompilationUnit cu, String projectPath, String filePath,
            BiFunction<String, MethodDeclaration, String> nodeIdOf, ContractIndex index) {
        List<com.huawei.hisi.neo4j.model.EntryPointNode> out = new ArrayList<>();
        for (ClassOrInterfaceDeclaration clazz : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            if (clazz.isInterface()) continue;
            String classFqn = qualifiedName(cu, clazz);
            List<String[]> parents = new ArrayList<>();
            for (ClassOrInterfaceType t : clazz.getImplementedTypes()) parents.add(new String[]{qualifiedType(cu, t), t.getNameAsString()});
            for (ClassOrInterfaceType t : clazz.getExtendedTypes()) parents.add(new String[]{qualifiedType(cu, t), t.getNameAsString()});
            if (parents.isEmpty()) continue;

            // 沿父类型链收集「方法名/参数个数 → [动词, 父类型类级前缀 + 方法路径]」
            Map<String, String[]> inherited = new HashMap<>();
            collectInheritedMappings(parents, "", inherited, new HashSet<>(), index);
            if (inherited.isEmpty()) continue;

            for (MethodDeclaration m : clazz.getMethods()) {
                boolean own = m.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("Mapping"));
                if (own) continue;
                String[] mapping = inherited.get(m.getNameAsString() + "/" + m.getParameters().size());
                if (mapping == null) continue;
                // 提供方契约：这个实现方法「实现的是哪个接口的哪个方法」，按接口全限定名登记签名，
                // 让消费方 Feign（继承同一个共享 API）能按全限定名精确对上，而不是只靠路径推定
                RpcFacts.RpcContract contract = contractOfImplemented(m, mapping, parents, index);
                if (contract != null) {
                    contract.setProjectPath(projectPath);
                    contract.setFilePath(filePath);
                    contract.setMethodNodeId(nodeIdOf.apply(classFqn, m));
                    index.index(contract);
                }
                // mapping[1] 是「父接口类级前缀 + 方法路径」，就是 Spring 对外暴露的路径；子类自己的类级前缀不参与
                String path = mapping[1];
                out.add(com.huawei.hisi.neo4j.model.EntryPointNode.builder()
                        .entryId(projectPath + ":HTTP_" + classFqn + "." + m.getNameAsString())
                        .entryType(com.huawei.hisi.neo4j.model.EntryPointNode.TYPE_HTTP)
                        .entryKey(mapping[0] + " " + path)
                        .entryInfo(null)
                        .projectPath(projectPath)
                        .methodNodeId(nodeIdOf.apply(classFqn, m))
                        // 实现类上的入口是真实端点（映射虽然声明在父接口上）
                        .interfaceDeclared(false)
                        .build());
            }
        }
        return out;
    }

    /**
     * 实现方法 → 提供方契约：在父接口链上找到「声明了这个方法」的接口，签名 = 接口全限定名.方法名(接口方法的参数类型)。
     * 参数类型按接口方法的声明解析（而不是实现类），与消费侧 Feign 的出站签名对齐。
     */
    private RpcFacts.RpcContract contractOfImplemented(MethodDeclaration impl, String[] mapping,
                                                      List<String[]> parents, ContractIndex index) {
        for (String[] parent : parents) {
            String fqn = parent[0];
            if (fqn == null) continue;
            ClassOrInterfaceDeclaration decl = findDeclarationByFqn(fqn, index);
            if (decl == null) continue;
            for (MethodDeclaration pm : decl.getMethods()) {
                if (!pm.getNameAsString().equals(impl.getNameAsString()) || pm.getParameters().size() != impl.getParameters().size()) continue;
                CompilationUnit pcu = decl.findCompilationUnit().orElse(null);
                String signature = RpcFacts.signatureOf(fqn, pm.getNameAsString(), paramTypes(pcu, pm));
                return RpcFacts.RpcContract.builder()
                        .className(qualifiedName(pcu, decl)).methodName(pm.getNameAsString())
                        .interfaceName(fqn).rpcSignature(signature).protocol(PROTO_FEIGN)
                        .version(mapping[0]).group(mapping[1]).line(pm.getBegin().map(x -> x.line).orElse(0))
                        .build();
            }
            // 继续沿父接口的父接口找
            List<String[]> grand = new ArrayList<>();
            CompilationUnit pcu = decl.findCompilationUnit().orElse(null);
            for (ClassOrInterfaceType t : decl.getImplementedTypes()) grand.add(new String[]{qualifiedType(pcu, t), t.getNameAsString()});
            for (ClassOrInterfaceType t : decl.getExtendedTypes()) grand.add(new String[]{qualifiedType(pcu, t), t.getNameAsString()});
            RpcFacts.RpcContract deeper = contractOfImplemented(impl, mapping, grand, index);
            if (deeper != null) return deeper;
        }
        return null;
    }

    private void collectInheritedMappings(List<String[]> parents, String prefix, Map<String, String[]> out,
                                          Set<String> seen, ContractIndex index) {
        for (String[] parent : parents) {
            String fqn = parent[0];
            if (fqn == null || !seen.add(fqn)) continue;
            ClassOrInterfaceDeclaration decl = findDeclarationByFqn(fqn, index);
            if (decl == null) continue;
            String parentPrefix = joinPath(prefix, classLevelMappingPath(fqn, index));
            for (MethodDeclaration pm : decl.getMethods()) {
                String verb = methodMappingVerb(pm), mpath = methodMappingPath(pm);
                if ("ANY".equals(verb) && mpath.isEmpty() && !pm.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("Mapping"))) continue;
                out.putIfAbsent(pm.getNameAsString() + "/" + pm.getParameters().size(), new String[]{verb, joinPath(parentPrefix, mpath)});
            }
            List<String[]> grand = new ArrayList<>();
            CompilationUnit pcu = decl.findCompilationUnit().orElse(null);
            for (ClassOrInterfaceType t : decl.getImplementedTypes()) grand.add(new String[]{qualifiedType(pcu, t), t.getNameAsString()});
            for (ClassOrInterfaceType t : decl.getExtendedTypes()) grand.add(new String[]{qualifiedType(pcu, t), t.getNameAsString()});
            collectInheritedMappings(grand, parentPrefix, out, seen, index);
        }
    }

    /** 接口（含父接口链）上声明的全部方法。 */
    private List<MethodDeclaration> feignMethods(String ifaceFqn, ContractIndex index) {
        List<MethodDeclaration> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        collectFeignMethods(ifaceFqn, index, out, seen);
        return out;
    }

    private void collectFeignMethods(String ifaceFqn, ContractIndex index, List<MethodDeclaration> out, Set<String> seen) {
        if (!seen.add(ifaceFqn)) return;
        ClassOrInterfaceDeclaration decl = findDeclarationByFqn(ifaceFqn, index);
        if (decl == null) return;
        out.addAll(decl.getMethods());
        CompilationUnit cu = decl.findCompilationUnit().orElse(null);
        for (ClassOrInterfaceType parent : decl.getExtendedTypes()) {
            String parentFqn = qualifiedType(cu, parent);
            if (parentFqn != null) collectFeignMethods(parentFqn, index, out, seen);
        }
    }

    private ClassOrInterfaceDeclaration findDeclarationByFqn(String fqn, ContractIndex index) {
        ClassOrInterfaceDeclaration local = index.localDeclarations.get(fqn);
        if (local != null) return local;
        // 兼容没走 collectContracts、直接把编译单元加进 units 的用法
        for (CompilationUnit cu : index.units) {
            for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
                if (qualifiedName(cu, c).equals(fqn)) return c;
            }
        }
        // 父接口在别的项目里（共享 API 独立仓库）：先查本进程建图时累积的注册表，没有再按定位器去读源文件
        ClassOrInterfaceDeclaration cached = ContractIndex.GLOBAL_DECLARATIONS.get(fqn);
        return cached != null ? cached : loadExternalDeclaration(fqn);
    }

    static {
        // 现场解析别的项目里的源文件（共享 API 的父接口）：按最新语法解析，别因为 sealed / switch 模式匹配之类的新写法解析失败
        com.github.javaparser.StaticJavaParser.getParserConfiguration()
            .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.BLEEDING_EDGE);
    }

    private java.util.function.Function<String, java.nio.file.Path> externalSourceLocator;
    /** 本轮建图里已确认外部图谱查不到的类名缓存（避免对三方 jar 里的常量类反复查 Neo4j）。 */
    private final Set<String> externalLookupMisses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 每轮建图开始时调用（与 {@link ContractIndex#clearGlobal()} 成对）：清掉跨轮临时缓存。
     * 2026-12-30：miss 记录此前跨轮累积——某类本轮查不到（图谱未建好），下轮也永远不再查。
     */
    public void clearPerBuildCaches() {
        externalLookupMisses.clear();
    }
    /** 占位符键 → 项目自己配置里的值（@Value("${key}") 没有默认值时对回 application.yml 等）。静态绑定：本类是单例、建图串行，静态辅助方法直接用。 */
    private static java.util.function.Function<String, String> configValueResolver;

    /**
     * 注册表里也没有（典型场景：后端重启后只重建了实现方/消费方，API 或常量仓库没有跟着重建）：请定位器给出这个类在别的项目里的源文件，
     * 现场解析后把文件内全部类声明一起登记。定位器查图谱里同名类的 filePath——图谱是持久的，所以不依赖「先重建 API/常量项目」。
     * 读不到就返回 null，调用方按解析不出处理（不猜）。
     */
    private ClassOrInterfaceDeclaration loadExternalDeclaration(String fqn) {
        if (externalSourceLocator == null || fqn == null || fqn.isBlank()) return null;
        if (externalLookupMisses.contains(fqn)) return null;
        java.nio.file.Path source;
        try {
            source = externalSourceLocator.apply(fqn);
        } catch (Exception e) {
            log.debug("[XService] 定位外部声明失败 {}: {}", fqn, e.getMessage());
            externalLookupMisses.add(fqn);
            return null;
        }
        if (source == null || !java.nio.file.Files.isRegularFile(source)) {
            externalLookupMisses.add(fqn);
            return null;
        }
        try {
            CompilationUnit cu = com.github.javaparser.StaticJavaParser.parse(source);
            ClassOrInterfaceDeclaration matched = null;
            for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
                String cFqn = qualifiedName(cu, c);
                ContractIndex.GLOBAL_DECLARATIONS.put(cFqn, c);
                ContractIndex.GLOBAL_UNITS.put(cFqn, cu);
                if (cFqn.equals(fqn)) {
                    matched = c;
                }
            }
            if (matched != null) {
                log.info("[XService] 本项目没有 {}，已从 {} 的源文件加载", fqn, source);
                return matched;
            }
        } catch (Exception e) {
            log.warn("[XService] 解析外部声明失败 {} ({}): {}", fqn, source, e.getMessage());
        }
        externalLookupMisses.add(fqn);
        return null;
    }

    /** 声明所在的编译单元：先查本项目，再查跨项目注册表。 */
    private static CompilationUnit unitOf(ClassOrInterfaceDeclaration decl, ContractIndex index) {
        CompilationUnit own = decl.findCompilationUnit().orElse(null);
        if (own != null) return own;
        return ContractIndex.GLOBAL_UNITS.get(qualifiedNameOf(decl));
    }

    private static String qualifiedNameOf(ClassOrInterfaceDeclaration decl) {
        CompilationUnit cu = decl.findCompilationUnit().orElse(null);
        return cu == null ? decl.getNameAsString() : qualifiedName(cu, decl);
    }

    /** 简单类名 → 全限定名（按 import 还原；同包的类型用符号求解确认；还原不出原样返回）。 */
    private static String simpleToQualified(CompilationUnit cu, String simple, String fallback) {
        if (cu == null) return fallback;
        Optional<String> imported = cu.getImports().stream()
                .filter(i -> i.getName().getIdentifier().equals(simple) && !i.isStatic())
                .map(i -> i.getNameAsString()).findFirst();
        if (imported.isPresent()) return imported.get();
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        if (!pkg.isEmpty() && isTypeInPackage(pkg + "." + simple)) return pkg + "." + simple;
        return fallback;
    }

    private List<RpcFacts.RpcContract> dubboContract(CompilationUnit cu, ClassOrInterfaceDeclaration impl, String implFqn,
                                                      AnnotationExpr ann, String projectPath, String filePath) {
        List<RpcFacts.RpcContract> out = new ArrayList<>();
        String iface = annotationType(ann, "interfaceName");
        if (iface == null) {
            // interfaceName 没显式给：取实现类直接实现的第一个接口（Dubbo 约定一个实现类暴露一个接口）
            iface = impl.getImplementedTypes().stream().map(t -> qualifiedType(cu, t))
                    .filter(t -> t != null && !t.startsWith("java.")).findFirst().orElse(null);
        }
        if (iface == null) return out;
        String version = nz(annotationString(ann, "version")), group = nz(annotationString(ann, "group"));
        for (MethodDeclaration m : impl.getMethods()) {
            if (!m.isPublic()) continue;
            out.add(RpcFacts.RpcContract.builder()
                    .projectPath(projectPath).className(implFqn).methodName(m.getNameAsString())
                    .interfaceName(iface).rpcSignature(RpcFacts.signatureOf(iface, m.getNameAsString(), paramTypes(cu, m)))
                    .protocol(PROTO_DUBBO).version(version).group(group)
                    .filePath(filePath).line(m.getBegin().map(p -> p.line).orElse(0)).build());
        }
        return out;
    }

    /**
     * gRPC 提供方契约：一个实现类对应一个 service，每个 public 方法一条契约。
     * {@code class XxxServiceImpl extends XxxGrpc.XxxImplBase} 的契约接口是 {@code XxxGrpc}（外部类），
     * 与消费方 {@code XxxGrpc.XxxBlockingStub} 剥掉 Stub 后缀后的名字一致。
     * 一元 RPC 的实现签名带尾随的 {@code StreamObserver<X>} 参数，而消费方 stub 方法没有——剥掉才精确相等。
     */
    private List<RpcFacts.RpcContract> grpcContracts(CompilationUnit cu, ClassOrInterfaceDeclaration impl, String implFqn,
                                                     String projectPath, String filePath) {
        String outer = impl.getExtendedTypes().stream().map(t -> qualifiedType(cu, t))
                .filter(t -> t != null && t.contains("."))
                .map(t -> t.replaceAll("\\.[A-Za-z0-9_]+(Async)?ImplBase$", ""))
                .findFirst().orElse(null);
        List<RpcFacts.RpcContract> out = new ArrayList<>();
        for (MethodDeclaration m : impl.getMethods()) {
            if (!m.isPublic()) continue;
            List<String> params = new ArrayList<>(paramTypes(cu, m));
            // 一元 RPC：最后一个参数是 StreamObserver<响应>，消费方 stub 方法没有它
            if (params.size() >= 2 && params.get(params.size() - 1).endsWith("StreamObserver")) {
                params.remove(params.size() - 1);
            }
            out.add(RpcFacts.RpcContract.builder()
                    .projectPath(projectPath).className(implFqn).methodName(m.getNameAsString())
                    .interfaceName(outer == null ? implFqn : outer)
                    .rpcSignature(RpcFacts.signatureOf(outer == null ? implFqn : outer, m.getNameAsString(), params))
                    .protocol(PROTO_GRPC)
                    .filePath(filePath).line(m.getBegin().map(p -> p.line).orElse(0)).build());
        }
        return out;
    }

    private String nodeIdOf(String classFqn, String methodName, ClassOrInterfaceDeclaration clazz) {
        BiFunction<String, MethodDeclaration, String> f = methodNodeIdOf;
        if (f == null) return null;
        for (MethodDeclaration m : clazz.getMethods()) {
            if (m.getNameAsString().equals(methodName)) return f.apply(classFqn, m);
        }
        return null;
    }

    // ──────────────────────────── 阶段二：出站调用 ────────────────────────────

    /**
     * 解析一个文件里全部方法体内的出站调用。
     *
     * @param methodNodeIdOf 由「类全限定名 + 方法声明」算出与 Method 节点一致的 nodeId（由调用方传入，保证格式一致）
     */
    public List<RpcFacts.OutboundCall> scanOutbound(CompilationUnit cu, String projectPath,
                                                    BiFunction<String, MethodDeclaration, String> methodNodeIdOf,
                                                    ContractIndex index) {
        List<RpcFacts.OutboundCall> calls = new ArrayList<>();
        cu.findAll(ClassOrInterfaceDeclaration.class).forEach(clazz -> {
            String classFqn = qualifiedName(cu, clazz);
            // 字段名 → [协议, 接口全限定名, version, group]（@DubboReference / @GrpcClient）
            Map<String, String[]> fieldRpc = new HashMap<>();
            for (FieldDeclaration field : clazz.getFields()) {
                AnnotationExpr dubboRef = firstAnnotation(field, "DubboReference", "Reference");
                String iface;
                if (dubboRef != null) {
                    iface = annotationType(dubboRef, "interfaceName");
                    if (iface == null && field.getElementType() instanceof ClassOrInterfaceType) {
                        iface = qualifiedType(cu, field.getElementType());
                    }
                    fieldRpc.put(field.getVariable(0).getNameAsString(), new String[]{PROTO_DUBBO, iface,
                            nz(annotationString(dubboRef, "version")), nz(annotationString(dubboRef, "group"))});
                    continue;
                }
                AnnotationExpr grpcClient = annotation(field, "GrpcClient");
                if (grpcClient != null && field.getElementType() instanceof ClassOrInterfaceType) {
                    fieldRpc.put(field.getVariable(0).getNameAsString(),
                            new String[]{PROTO_GRPC, qualifiedType(cu, field.getElementType()), "", ""});
                }
            }

            // 服务发现：方法里只有一处 discoveryClient.getInstances("svc-x") 时，URL 解析不出的 HTTP 调用可归到 svc-x
            Map<MethodDeclaration, String> discovery = new HashMap<>();
            for (MethodDeclaration method : clazz.getMethods()) {
                String single = singleDiscoveryTarget(method);
                if (single != null) discovery.put(method, single);
            }

            for (MethodDeclaration method : clazz.getMethods()) {
                String nodeId = methodNodeIdOf.apply(classFqn, method);
                for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                    classify(cu, call, fieldRpc, index, discovery.get(method))
                        .ifPresent(ob -> calls.add(locate(ob, call, projectPath, classFqn, method, nodeId)));
                }
                // WebClient / RestClient 的链式调用：URL 在 .uri(…) 里，动词在 .get()/.post() 里，上面的按接收者分类认不出来
                for (Located chain : httpFluentChains(cu, method)) {
                    calls.add(locate(chain.call(), chain.expr(), projectPath, classFqn, method, nodeId));
                }
            }
        });
        return calls;
    }

    private record Located(RpcFacts.OutboundCall call, MethodCallExpr expr) {
    }

    /** 补上调用方与位置信息，得到一条完整的出站调用。 */
    private static RpcFacts.OutboundCall locate(RpcFacts.OutboundCall ob, MethodCallExpr call, String projectPath,
                                                String classFqn, MethodDeclaration method, String nodeId) {
        ob.setCallerMethodNodeId(nodeId);
        ob.setCallerClassName(classFqn);
        ob.setCallerMethodName(method.getNameAsString());
        ob.setProjectPath(projectPath);
        ob.setCallLine(String.valueOf(call.getBegin().map(p -> p.line).orElse(0)));
        String ev = call.toString().replaceAll("\\s+", " ").trim();
        ev = ev.length() > 200 ? ev.substring(0, 200) : ev;
        // 服务发现归因的证据保留在最前（discoveryFallback 里写过），调用文本接在后面
        String existing = ob.getEvidence();
        ob.setEvidence(existing != null && existing.startsWith("discovery:") ? existing + " :: " + ev : ev);
        // 稳定 id：调用方方法 + 调用行 + 协议 + 目标，重建后幂等
        ob.setOutboundId(projectPath + ":" + nodeId.hashCode() + ":" + ob.getCallLine() + ":" + ob.getProtocol()
                + ":" + nz(ob.getTargetInterface()) + "." + nz(ob.getTargetMethod()));
        return ob;
    }

    private Optional<RpcFacts.OutboundCall> classify(CompilationUnit cu, MethodCallExpr call,
                                                     Map<String, String[]> fieldRpc, ContractIndex index, String discoveryService) {
        String scopeType = scopeDeclarationType(call);
        String scopeName = call.getScope().map(Object::toString).orElse("");
        String targetMethod = call.getNameAsString();
        // 符号求解失败（依赖 jar 不在求解器里是常态）：按源码还原接收者的声明类型
        if (scopeType == null) {
            scopeType = sourceLevelScopeType(cu, call, fieldRpc, index);
        }
        // 内联创建的接收者：new RestTemplate().getForObject(…) 的 scope 是 ObjectCreationExpr，按创建的类型还原
        if (scopeType == null && call.getScope().isPresent()
                && call.getScope().get() instanceof com.github.javaparser.ast.expr.ObjectCreationExpr creation) {
            scopeType = qualifiedType(cu, creation.getType());
        }

        // 1) 字段上带 RPC 注解：Dubbo / gRPC（字段类型可能是接口本身，也可能是 Stub）
        String[] f = fieldRpc.get(scopeName);
        if (f != null && f[1] != null) {
            if (PROTO_DUBBO.equals(f[0])) {
                return Optional.of(RpcFacts.OutboundCall.builder().protocol(PROTO_DUBBO)
                        .targetInterface(f[1]).targetMethod(targetMethod).paramTypes(paramTypesOfCall(call, f[1], index))
                        .version(f[2]).group(f[3]).build());
            }
            String outer = f[1].replaceAll("\\.[A-Za-z0-9_]+(Blocking|Future|Async)?Stub$", "").replaceAll("\\.[A-Za-z0-9_]+(Async)?ImplBase$", "");
            return Optional.of(RpcFacts.OutboundCall.builder().protocol(PROTO_GRPC)
                    .targetInterface(outer).targetMethod(targetMethod).paramTypes(paramTypesOfCall(call, outer, index)).build());
        }

        // 2) 接收者声明类型命中契约接口：Feign / Dubbo / gRPC
        String proto = scopeType == null ? null : index.interfaceProtocol.get(scopeType);
        // 索引里没有：可能是依赖 jar 里的 Feign 客户端（声明在别的项目里），读它的源文件确认后再判
        if (proto == null && scopeType != null) {
            proto = externalFeignProtocol(scopeType, index);
        }
        if (proto != null) {
            // Feign：契约类型上溯到「声明该方法的接口」——Feign 客户端继承共享 API 时就是父接口，
            // 与提供方 Controller 实现的接口是同一个全限定名，匹配才能精确
            String contractType = PROTO_FEIGN.equals(proto)
                    ? index.feignMethodOwner.getOrDefault(scopeType + "." + targetMethod, scopeType) : scopeType;
            RpcFacts.OutboundCall ob = RpcFacts.OutboundCall.builder().protocol(proto)
                    .targetInterface(contractType).targetMethod(targetMethod)
                    .paramTypes(paramTypesOfCall(call, contractType, index)).build();
            if (PROTO_FEIGN.equals(proto)) {
                ob.setTargetServiceName(index.feignServiceName.get(scopeType));
                FeignMapping fm = feignMappingOf(scopeType, targetMethod, index);
                if (fm != null) { ob.setHttpMethod(fm.verb()); ob.setPath(fm.path()); }
            } else if (PROTO_DUBBO.equals(proto)) {
                String q = index.dubboQualifier.get(scopeType);
                if (q != null && q.contains("|")) { ob.setVersion(q.substring(0, q.indexOf('|'))); ob.setGroup(q.substring(q.indexOf('|') + 1)); }
            }
            return Optional.of(ob);
        }

        // 3) HTTP 客户端 / MQ 生产者：按接收者声明类型判定，不按方法名猜
        if (scopeType != null && HTTP_CLIENT_TYPES.contains(scopeType)) {
            return httpCall(call, targetMethod, discoveryService);
        }
        if (scopeType != null && MQ_PRODUCER_TYPES.contains(scopeType)) {
            return mqCall(call, scopeType, targetMethod);
        }
        // 4) 符号求解失败的降级：仅在项目里有 gRPC 实现时，把 xxxStub/xxxBlockingStub 的调用当 gRPC
        if (scopeType == null && !index.grpcImplClasses.isEmpty() && scopeName.toLowerCase().endsWith("stub")) {
            return Optional.of(RpcFacts.OutboundCall.builder().protocol(PROTO_GRPC).targetMethod(targetMethod)
                    .paramTypes("").evidence("unresolved-scope").build());
        }
        return Optional.empty();
    }

    /**
     * 源码级还原接收者的声明类型（求解器缺依赖时的降级）。
     * 只认「字段声明类型」这一种确定信号：{@code private UserClient userClient; userClient.getUser(id)}
     * → 按字段的类型名 + import 还原全限定名。局部变量、链式调用不猜。
     */
    private String sourceLevelScopeType(CompilationUnit cu, MethodCallExpr call, Map<String, String[]> fieldRpc, ContractIndex index) {
        if (call.getScope().isEmpty() || !(call.getScope().get() instanceof com.github.javaparser.ast.expr.NameExpr name)) {
            return null;
        }
        String var = name.getNameAsString();
        // 构造器入参也是常见的注入方式：OrderService(UserClient userClient, …)
        com.github.javaparser.ast.body.MethodDeclaration enclosing = call.findAncestor(com.github.javaparser.ast.body.MethodDeclaration.class).orElse(null);
        if (enclosing != null) {
            for (com.github.javaparser.ast.body.Parameter param : enclosing.getParameters()) {
                if (param.getNameAsString().equals(var)) {
                    return qualifiedType(cu, param.getType());
                }
            }
        }
        com.github.javaparser.ast.body.ClassOrInterfaceDeclaration owner = call.findAncestor(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) return null;
        for (FieldDeclaration field : owner.getFields()) {
            for (var v : field.getVariables()) {
                if (v.getNameAsString().equals(var)) {
                    return qualifiedType(cu, field.getElementType());
                }
            }
        }
        return null;
    }

    private record FeignMapping(String verb, String path) {
    }

    private FeignMapping feignMappingOf(String ifaceFqn, String methodName, ContractIndex index) {
        for (MethodDeclaration m : feignMethods(ifaceFqn, index)) {
            if (!m.getNameAsString().equals(methodName)) continue;
            return new FeignMapping(methodMappingVerb(m), normalizeTemplate(joinPath(classLevelMappingPath(ifaceFqn, index), methodMappingPath(m))));
        }
        return null;
    }

    private Optional<RpcFacts.OutboundCall> httpCall(MethodCallExpr call, String targetMethod, String discoveryService) {
        if (call.getArguments().isEmpty()) return Optional.empty();
        Expression arg0 = call.getArgument(0);
        String url = null;
        String builderVerb = null;
        // OkHttp / Java HttpClient：第 0 个实参是 Request / HttpRequest（URL 在构造它的 Builder 里），
        // 其余客户端第 0 个实参就是 URL 字符串
        UrlAndVerb fromRequest = requestUrlOf(arg0, call);
        if (fromRequest != null) {
            url = fromRequest.url();
            builderVerb = fromRequest.verb();
        } else {
            url = resolveStringExpr(arg0, call, 0);
        }
        if (url == null) {
            return discoveryFallback(call, targetMethod, null, discoveryService);
        }
        String host = extractHost(url);
        String path = normalizeTemplate(extractPath(url));
        // 主机名解析不出 / 主机名里有未解析的变量：要么不是跨服务调用，要么只能靠服务发现归因
        if (host == null || host.contains("{}") || path.contains("{}:")) {
            return discoveryFallback(call, targetMethod, url, discoveryService);
        }
        String verb = builderVerb != null ? builderVerb : inferHttpVerb(targetMethod, call);
        return Optional.of(RpcFacts.OutboundCall.builder().protocol(PROTO_HTTP)
                .targetMethod(targetMethod)
                .httpMethod(verb).path(path)
                .targetServiceName(host).build());
    }

    /** URL 解析不出、但方法里恰好只对 discoveryClient.getInstances("svc-x") 发过发现请求：归到 svc-x，路径取 URL 里的字面量部分。 */
    private Optional<RpcFacts.OutboundCall> discoveryFallback(MethodCallExpr call, String targetMethod, String unresolvedUrl,
                                                             String discoveryService) {
        if (discoveryService == null || unresolvedUrl == null) return Optional.empty();
        String path = discoveryPathFrom(unresolvedUrl);
        if (path == null) return Optional.empty();
        RpcFacts.OutboundCall ob = RpcFacts.OutboundCall.builder().protocol(PROTO_HTTP)
                .targetMethod(targetMethod)
                .httpMethod(inferHttpVerb(targetMethod, call)).path(normalizeTemplate(path))
                .targetServiceName(discoveryService).build();
        ob.setEvidence("discovery:getInstances(" + discoveryService + ")");
        return Optional.of(ob);
    }

    /** 从带未解析变量的 URL 里取路径的字面量部分："http://{}:{}/items/{}" → "/items/{}"。 */
    private static String discoveryPathFrom(String url) {
        String[] pieces = url.split("\\{\\}", -1);
        String last = null;
        for (String piece : pieces) {
            int slash = piece.indexOf('/');
            if (slash >= 0) last = piece.substring(slash);
        }
        if (last == null) return null;
        return url.endsWith("{}") ? last + "{}" : last;
    }

    /** 方法里只有一个「发现调用」且服务名是字面量时返回它，否则 null。 */
    private static String singleDiscoveryTarget(MethodDeclaration method) {
        Set<String> services = new LinkedHashSet<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("getInstances") || call.getArguments().isEmpty()) continue;
            String lit = literalString(call.getArgument(0));
            if (lit != null && !lit.isBlank() && !lit.contains("{")) services.add(lit);
        }
        return services.size() == 1 ? services.iterator().next() : null;
    }

    /** OkHttp / Java HttpClient 的 Request 实参 → [URL, Builder 里写的动词]。URL 从变量的初始化链或内联 Builder 里取。 */
    private static UrlAndVerb requestUrlOf(Expression arg, Node context) {
        if (arg instanceof NameExpr name) {
            Expression value = variableValue(name.getNameAsString(), context);
            if (value == null) return null;
            return urlAndVerbInBuilder(value);
        }
        return urlAndVerbInBuilder(arg);
    }

    private record UrlAndVerb(String url, String verb) {
    }

    /**
     * 在 Request/HttpRequest 的构造链里找 URL 与动词：
     * {@code new Request.Builder().url("http://x")}、{@code URI.create("http://x")}、{@code HttpUrl.parse("…")}；
     * 动词取 Builder 链上的 .get()/.post()/…/.method("VERB", body)。
     */
    private static UrlAndVerb urlAndVerbInBuilder(Expression e) {
        String url = null;
        String verb = null;
        for (MethodCallExpr mc : e.findAll(MethodCallExpr.class)) {
            String n = mc.getNameAsString();
            String lower = n.toLowerCase(Locale.ROOT);
            if (!mc.getArguments().isEmpty()) {
                if (lower.equals("url") || lower.equals("uri")) {
                    String lit = resolveStringExpr(mc.getArgument(0), mc, 0);
                    if (lit != null) url = lit;
                    continue;
                }
                boolean uriCreate = lower.equals("create")
                        && mc.getScope().filter(s -> s.toString().equals("URI")).isPresent();
                boolean httpUrl = (lower.equals("parse") || lower.equals("get"))
                        && mc.getScope().filter(s -> s.toString().equals("HttpUrl")).isPresent();
                if (uriCreate || httpUrl) {
                    String lit = resolveStringExpr(mc.getArgument(0), mc, 0);
                    if (lit != null) url = lit;
                    continue;
                }
                if (lower.equals("method") && mc.getArguments().size() >= 2) {
                    String lit = literalString(mc.getArgument(0));
                    if (lit != null && !lit.isBlank()) verb = lit.toUpperCase(Locale.ROOT);
                }
            }
            if (verb == null) {
                verb = switch (lower) {
                    case "get" -> "GET";
                    case "post" -> "POST";
                    case "put" -> "PUT";
                    case "delete" -> "DELETE";
                    case "patch" -> "PATCH";
                    case "head" -> "HEAD";
                    default -> null;
                };
            }
        }
        return url == null ? null : new UrlAndVerb(url, verb);
    }

    /** 变量在「调用点之前」最近一次赋值 / 字段初始化的表达式（解析 URL 变量与 Request 变量共用）。 */
    private static Expression variableValue(String name, Node context) {
        int line = context.getBegin().map(p -> p.line).orElse(Integer.MAX_VALUE);
        com.github.javaparser.ast.body.MethodDeclaration enclosing = context.findAncestor(com.github.javaparser.ast.body.MethodDeclaration.class).orElse(null);
        if (enclosing != null) {
            Expression best = null;
            int bestLine = -1;
            for (VariableDeclarationExpr decl : enclosing.findAll(VariableDeclarationExpr.class)) {
                for (VariableDeclarator v : decl.getVariables()) {
                    if (!v.getNameAsString().equals(name) || v.getInitializer().isEmpty()) continue;
                    int l = decl.getBegin().map(p -> p.line).orElse(0);
                    if (l >= line || l < bestLine) continue;
                    best = v.getInitializer().get();
                    bestLine = l;
                }
            }
            for (AssignExpr assign : enclosing.findAll(AssignExpr.class)) {
                if (!(assign.getTarget() instanceof NameExpr target) || !target.getNameAsString().equals(name)) continue;
                int l = assign.getBegin().map(p -> p.line).orElse(0);
                if (l >= line || l < bestLine) continue;
                best = assign.getValue();
                bestLine = l;
            }
            if (best != null) return best;
        }
        for (VariableDeclarator v : fieldDeclarators(context, name)) {
            if (v.getInitializer().isPresent()) return v.getInitializer().get();
        }
        return null;
    }

    private Optional<RpcFacts.OutboundCall> mqCall(MethodCallExpr call, String templateType, String targetMethod) {
        if (call.getArguments().isEmpty()) return Optional.empty();
        String a0 = resolveStringExpr(call.getArgument(0), call, 0);
        String a1 = call.getArguments().size() > 1 ? resolveStringExpr(call.getArgument(1), call, 0) : null;
        String topic = null;
        if (templateType.contains("Rabbit")) {
            if (a0 == null) return Optional.empty();
            // (exchange, routingKey, payload) → exchange|routingKey；(routingKey, payload) → |routingKey
            topic = call.getArguments().size() >= 3 && a1 != null ? a0 + "|" + a1 : "|" + a0;
        } else {
            topic = a0;
        }
        return topic == null ? Optional.empty()
                : Optional.of(RpcFacts.OutboundCall.builder().protocol(PROTO_MQ).targetMethod(targetMethod)
                        .topic(topic.trim()).build());
    }

    // ──────────────────────────── 解析辅助 ────────────────────────────

    /** 当前项目的类型求解器：由调用方在建图开始时用 {@link #bind} 注入，用来算接收者的声明类型。静态绑定：本类是单例、建图串行，静态辅助方法直接用。 */
    private static volatile CombinedTypeSolver solver;
    /** 由「类全限定名 + 方法声明」算出与 Method 节点一致的 nodeId；与建图主路径同一公式。 */
    private BiFunction<String, MethodDeclaration, String> methodNodeIdOf;

    /**
     * 绑定类型求解器与 nodeId 计算函数（每次建图调用一次；REUSE/WIPE 两种模式都适用）。
     * 本类是单例，这两个值只在一次建图期间有效；图谱生成队列本身串行，不会并发建图。
     */
    public void bind(CombinedTypeSolver solver, BiFunction<String, MethodDeclaration, String> methodNodeIdOf, String projectPath) {
        bind(solver, methodNodeIdOf, projectPath, null, null);
    }

    /**
     * 同上，并给定「外部声明定位器」：本项目没有某个类的声明时，由它给出该类在别的项目里的源文件
     * （共享 API 独立仓库的场景；后端重启后进程内的注册表是空的，全靠它）。
     */
    public void bind(CombinedTypeSolver solver, BiFunction<String, MethodDeclaration, String> methodNodeIdOf, String projectPath,
                     java.util.function.Function<String, java.nio.file.Path> externalSourceLocator) {
        bind(solver, methodNodeIdOf, projectPath, externalSourceLocator, null);
    }

    /**
     * 再加「配置项解析器」：占位符键 → 项目自己配置里的值（{@code @Value("${svc.url}")} 没有默认值时
     * 对回 application.yml 等文件；只有配置中心里有、项目配置里没有的仍然解析不出，不猜）。
     */
    public void bind(CombinedTypeSolver solver, BiFunction<String, MethodDeclaration, String> methodNodeIdOf, String projectPath,
                     java.util.function.Function<String, java.nio.file.Path> externalSourceLocator,
                     java.util.function.Function<String, String> configValueResolver) {
        this.solver = solver;
        this.methodNodeIdOf = methodNodeIdOf;
        this.boundProjectPath = projectPath;
        this.externalSourceLocator = externalSourceLocator;
        this.externalLookupMisses.clear();
        this.configValueResolver = configValueResolver;
        JavaConstantResolver.setExternalDeclarationLoader(
                externalSourceLocator != null ? this::loadExternalDeclaration : null);
    }

    private String boundProjectPath;

    /**
     * 调用点接收者（scope 表达式）的类型全限定名——注意是「接收者的类型」而不是「被调方法声明所在的类型」：
     * {@code userClient.getUser(id)} 的接收者是 UserClient，而方法声明在父接口 UserApi 上；
     * 契约索引按 @FeignClient 所在的接口（UserClient）登记，所以这里必须返回 UserClient，
     * 由 classify 再把契约类型上溯到声明方法的接口。
     * 求解不出（接收者类型在依赖 jar 里、求解器没加载）返回 null，由调用方做源码级降级。
     */
    String scopeDeclarationType(MethodCallExpr call) {
        if (call.getScope().isEmpty()) return null;
        CombinedTypeSolver s = solver;
        if (s == null) return null;
        try {
            ResolvedType t = com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade.get(s).getType(call.getScope().get());
            if (t instanceof ResolvedReferenceType r) return r.getQualifiedName();
            if (t != null && t.isReferenceType()) return t.asReferenceType().getQualifiedName();
        } catch (Exception ignored) {
            // 缺依赖/推断失败：返回 null，由调用方按源码降级
        }
        return null;
    }

    /** 被调方法的形参类型（按声明解析，而不是按实参表达式）；解析不出时按契约声明做源码级还原，仍不行返回空串。 */
    String paramTypesOfCall(MethodCallExpr call, String receiverType, ContractIndex index) {
        try {
            ResolvedMethodDeclaration decl = call.resolve();
            List<String> types = new ArrayList<>(decl.getNumberOfParams());
            for (int i = 0; i < decl.getNumberOfParams(); i++) types.add(decl.getParam(i).getType().describe());
            if (!types.isEmpty() || decl.getNumberOfParams() == 0) return String.join(",", types);
        } catch (Exception ignored) {
            // 缺依赖：走源码级
        }
        if (receiverType == null) return "";
        for (MethodDeclaration m : feignMethods(receiverType, index)) {
            if (!m.getNameAsString().equals(call.getNameAsString())) continue;
            CompilationUnit cu = m.findCompilationUnit().orElse(null);
            if (cu == null) return "";
            return String.join(",", paramTypes(cu, m, index));
        }
        return "";
    }

    /** 形参类型还原成全限定名（源码级：按 import / 同包 / java.lang）；还原不了的保留原样。 */
    private static List<String> paramTypes(CompilationUnit cu, MethodDeclaration m) {
        return m.getParameters().stream().map(p -> {
            String q = qualifiedType(cu, p.getType());
            if (q != null) return q;
            String raw = p.getType().asString();
            // java.lang 下的常见类型没有 import
            return JAVA_LANG_TYPES.contains(raw) ? "java.lang." + raw : raw;
        }).toList();
    }

    /**
     * 同 {@link #paramTypes(CompilationUnit, MethodDeclaration)}，但声明来自别的项目时（共享 API、Feign 客户端所在的仓）
     * 同包类型由外部定位器确认后再补全限定名（见 {@link #typeFqn}），与提供方登记出来的签名逐字相等。
     */
    private List<String> paramTypes(CompilationUnit cu, MethodDeclaration m, ContractIndex index) {
        return m.getParameters().stream().map(p -> {
            String q = typeFqn(cu, p.getType(), index);
            if (q != null) return q;
            String raw = p.getType().asString();
            return JAVA_LANG_TYPES.contains(raw) ? "java.lang." + raw : raw;
        }).toList();
    }

    /**
     * 类型在它所在文件里的全限定名：先按 import / java.lang / 同包还原（{@link #qualifiedType}）。
     * 声明来自别的项目时，没写 import 的同包类型没法用本项目的求解器确认，改由外部定位器确认类真实存在后再补全限定名——
     * 提供方（API 在它自己项目里，求解器确认得到）登记出来的签名是全限定的，消费侧也还原成全限定才对得上。
     * 确认不了的保留原值：类型变量这类两边都解不出，保留简单名反而一致。
     */
    private String typeFqn(CompilationUnit cu, com.github.javaparser.ast.type.Type type, ContractIndex index) {
        String resolved = qualifiedType(cu, type);
        if (index.isLocalUnit(cu) || !(type instanceof ClassOrInterfaceType cit)) return resolved;
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        if (pkg.isEmpty()) return resolved;
        if (resolved == null) {
            // 没写 import 的简单类型名：要么同包的类，要么类型变量
            if (cit.getScope().isPresent()) return null;
            String fqn = pkg + "." + cit.getNameAsString();
            return externalDeclarationExists(fqn) ? fqn : null;
        }
        // 嵌套类型的外层类没解析出来（Outer.Inner 的 Outer 是同包的类）：补上包名再确认
        int dot = resolved.indexOf('.');
        if (dot > 0 && Character.isUpperCase(resolved.charAt(0))) {
            String fqn = pkg + "." + resolved;
            return externalDeclarationExists(fqn) ? fqn : resolved;
        }
        return resolved;
    }

    /** 别的项目里有没有这个类的源文件：先查本进程的注册表，没有再按定位器查图谱（查不到的建图期间会记住）。 */
    private boolean externalDeclarationExists(String fqn) {
        return ContractIndex.GLOBAL_DECLARATIONS.containsKey(fqn) || loadExternalDeclaration(fqn) != null;
    }

    private static final Set<String> JAVA_LANG_TYPES = Set.of("String", "Long", "Integer", "Boolean", "Double", "Float",
            "Short", "Byte", "Character", "Object", "Number", "Void");

    static String qualifiedName(CompilationUnit cu, ClassOrInterfaceDeclaration clazz) {
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        String name = clazz.getNameAsString();
        // 嵌套类带外层类名
        for (com.github.javaparser.ast.Node n = clazz.getParentNode().orElse(null); n instanceof ClassOrInterfaceDeclaration outer;
             n = n.getParentNode().orElse(null)) {
            name = outer.getNameAsString() + "." + name;
        }
        return pkg.isEmpty() ? name : pkg + "." + name;
    }

    /**
     * 类型（源码级）还原成全限定名：import → java.lang 常见类型 → 同包；泛型剥掉类型参数；数组取元素类型。
     * 还原不出（嵌套类型、通配符等）返回 null。
     */
    static String qualifiedType(CompilationUnit cu, com.github.javaparser.ast.type.Type type) {
        if (type == null) return null;
        com.github.javaparser.ast.type.Type t = type;
        if (t.isArrayType()) t = t.getElementType();
        // UserClient<Foo> / KafkaTemplate<String, String>：只看原始类型名，类型参数不参与匹配
        if (!(t instanceof ClassOrInterfaceType cit)) return null;
        String raw = cit.getNameAsString();
        if (raw.equals("var")) return null;
        if (cit.getScope().isPresent()) {
            String outer = simpleToQualified(cu, cit.getScope().get().toString(), cit.getScope().get().toString());
            return outer + "." + raw;
        }
        Optional<String> imported = cu.getImports().stream()
                .filter(i -> i.getName().getIdentifier().equals(raw) && !i.isStatic()).map(i -> i.getNameAsString()).findFirst();
        if (imported.isPresent()) return imported.get();
        if (JAVA_LANG_TYPES.contains(raw)) return "java.lang." + raw;
        // 同包：本编译单元里声明了它，或符号求解确认同包下确实有这个类型（同一项目的另一个文件）才算；
        // 否则可能来自未 import 的依赖，不猜
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        boolean declaredHere = cu.findAll(ClassOrInterfaceDeclaration.class).stream()
                .anyMatch(c -> c.getNameAsString().equals(raw));
        if (declaredHere && !pkg.isEmpty()) return pkg + "." + raw;
        if (!pkg.isEmpty() && isTypeInPackage(pkg + "." + raw)) return pkg + "." + raw;
        return pkg.isEmpty() ? raw : null;
    }

    /** 同包类型是不是项目源码里真实存在的（JavaParserTypeSolver 按源码根找得到）；找不到返回 false。 */
    private static boolean isTypeInPackage(String fqn) {
        CombinedTypeSolver s = solver;
        if (s == null) return false;
        try {
            // 求解器只有 ReflectionTypeSolver（JDK 类型）和 JavaParserTypeSolver（项目源码根）：
            // 项目自己的全限定名能解到声明（解不到会抛异常），就说明这个类型真实存在于同包源码里
            return s.solveType(fqn) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static AnnotationExpr annotation(NodeWithAnnotations<?> node, String simpleName) {
        return node.getAnnotations().stream().filter(a -> a.getNameAsString().equals(simpleName)).findFirst().orElse(null);
    }

    private static AnnotationExpr firstAnnotation(NodeWithAnnotations<?> node, String... names) {
        for (String n : names) {
            Optional<AnnotationExpr> a = node.getAnnotationByName(n);
            if (a.isPresent()) return a.get();
        }
        return null;
    }

    /** 注解的字符串属性；支持 {"a"} 数组、单成员、多个别名。 */
    static String annotationString(AnnotationExpr ann, String... keys) {
        if (ann == null) return null;
        if (ann instanceof SingleMemberAnnotationExpr s) return literal(s.getMemberValue());
        if (ann instanceof NormalAnnotationExpr na) {
            for (String key : keys) {
                for (MemberValuePair p : na.getPairs()) {
                    if (p.getNameAsString().equals(key)) return literal(p.getValue());
                }
            }
        }
        return null;
    }

    private static String literal(Expression e) {
        if (e instanceof StringLiteralExpr s) return s.getValue();
        if (e instanceof ArrayInitializerExpr arr && !arr.getValues().isEmpty()) return literal(arr.getValues().get(0));
        return e.toString().replaceAll("^\"|\"$", "");
    }

    /** 注解里的类型属性（interfaceClass = UserApi.class / interfaceName = "com.x.UserApi"）还原成全限定名。 */
    static String annotationType(AnnotationExpr ann, String... keys) {
        String s = annotationString(ann, keys);
        if (s == null) return null;
        String v = s.trim();
        if (v.endsWith(".class")) v = v.substring(0, v.length() - 6).trim();
        return v.isEmpty() ? null : v;
    }

    /** 提取 @FeignClient 的目标服务名：先按编译期常量求值，再解析 ${key} / ${key:default} 占位符。 */
    static String resolveFeignServiceName(AnnotationExpr feign) {
        String raw = JavaConstantResolver.resolveAnnotationString(feign, "name", "value");
        if (raw == null) raw = annotationString(feign, "name", "value");
        return resolvePlaceholders(raw);
    }

    /** 解析 ${key} / ${key:default}：优先查项目配置表，其次取默认值；都解不出返回 null。 */
    static String resolvePlaceholders(String raw) {
        if (raw == null) return null;
        Matcher m = PLACEHOLDER_FULL.matcher(raw);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(raw, last, m.start());
            String key = m.group(1).trim();
            String fallback = m.group(2);
            String configured = configValueResolver != null ? configValueResolver.apply(key) : null;
            if (configured != null && !configured.isBlank()) {
                sb.append(configured.trim());
            } else if (fallback != null && !fallback.trim().isEmpty()) {
                sb.append(fallback.trim());
            } else {
                return null;
            }
            last = m.end();
        }
        sb.append(raw.substring(last));
        String out = sb.toString().trim();
        return out.contains("${") ? null : out;
    }

    // ── HTTP 映射注解 ──

    /** 类级（含父接口链）的映射路径。 */
    String classLevelMappingPath(String ifaceFqn, ContractIndex index) {
        List<String> parts = new ArrayList<>();
        collectClassLevelPath(ifaceFqn, parts, new HashSet<>(), index);
        return String.join("", parts);
    }

    private void collectClassLevelPath(String ifaceFqn, List<String> parts, Set<String> seen, ContractIndex index) {
        if (!seen.add(ifaceFqn)) return;
        ClassOrInterfaceDeclaration decl = findDeclarationByFqn(ifaceFqn, index);
        if (decl == null) return;
        // 类级前缀 = @FeignClient(path=…) + @RequestMapping(value/path)，Feign 的 path 在前
        AnnotationExpr feign = annotation(decl, "FeignClient");
        String feignPath = feign == null ? null : pathValue(feign, "path");
        if (feignPath != null && !feignPath.isBlank()) parts.add(0, "/" + feignPath.replaceAll("^/+|/+$", ""));
        AnnotationExpr rm = annotation(decl, "RequestMapping");
        String p = rm == null ? null : pathValue(rm, "value", "path");
        if (p != null && !p.isBlank()) parts.add(0, "/" + p.replaceAll("^/+|/+$", ""));
        CompilationUnit cu = decl.findCompilationUnit().orElse(null);
        for (ClassOrInterfaceType parent : decl.getExtendedTypes()) {
            collectClassLevelPath(simpleToQualified(cu, parent.getNameAsString(), parent.getNameAsString()), parts, seen, index);
        }
    }

    /** 映射注解的路径值：严格按指定属性名（如 "path" 或 "value","path"）走编译期常量解析与占位符解析，求不出按原样文本回退。 */
    private static String pathValue(AnnotationExpr a, String... keys) {
        List<String> resolved = JavaConstantResolver.resolveAnnotationValues(a, keys);
        String val = !resolved.isEmpty() ? resolved.get(0) : annotationString(a, keys);
        if (val != null && val.contains("${")) {
            String expanded = resolvePlaceholders(val);
            if (expanded != null) return expanded;
        }
        return val;
    }

    static String methodMappingPath(MethodDeclaration m) {
        for (AnnotationExpr a : m.getAnnotations()) {
            if (!a.getNameAsString().endsWith("Mapping")) continue;
            String p = pathValue(a, "value", "path");
            return p == null || p.isBlank() ? "" : "/" + p.replaceAll("^/+|/+$", "");
        }
        return "";
    }

    /** 映射注解对应的 HTTP 动词；@RequestMapping 读 method 属性，不再一律当 GET。 */
    static String methodMappingVerb(MethodDeclaration m) {
        for (AnnotationExpr a : m.getAnnotations()) {
            String n = a.getNameAsString();
            switch (n) {
                case "GetMapping": return "GET";
                case "PostMapping": return "POST";
                case "PutMapping": return "PUT";
                case "DeleteMapping": return "DELETE";
                case "PatchMapping": return "PATCH";
                case "RequestMapping": {
                    if (a instanceof NormalAnnotationExpr na) {
                        for (MemberValuePair p : na.getPairs()) {
                            if (!p.getNameAsString().equals("method")) continue;
                            String v = p.getValue().toString();
                            Matcher mm = Pattern.compile("RequestMethod\\.([A-Z]+)").matcher(v);
                            if (mm.find()) return mm.group(1);
                        }
                    }
                    return "ANY";
                }
                default:
            }
        }
        return "ANY";
    }

    static String joinPath(String base, String sub) {
        String b = base == null ? "" : base.replaceAll("^/+|/+$", "");
        String s = sub == null ? "" : sub.replaceAll("^/+|/+$", "");
        String joined = (b.isEmpty() ? "" : "/" + b) + (s.isEmpty() ? "" : "/" + s);
        return joined.isEmpty() ? "/" : joined;
    }

    // ── HTTP URL 解析 ──

    /**
     * 把 URL / topic 实参解析成字符串。字面量直接用；拼接把能解析的部分拼起来，解析不了的尾巴（变量、方法返回值）记成 {}；
     * 变量按「调用点之前的方法内赋值 → 字段初始化 → {@code @Value("${key:default}")} 的默认值」找，只认能静态确定的值。
     * 解析不出返回 null，不猜。
     */
    static String resolveStringExpr(Expression e, Node context, int depth) {
        if (e == null || depth > 8) return null;
        String direct = literalString(e);
        if (direct != null) return direct;
        if (e instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
            String left = resolveStringExpr(be.getLeft(), context, depth + 1);
            if (left == null) return null;
            String right = be.getRight() instanceof StringLiteralExpr s ? s.getValue() : "{}";
            return left + right;
        }
        if (e instanceof NameExpr name) {
            return resolveVariableString(name.getNameAsString(), context, depth);
        }
        return null;
    }

    private static String literalString(Expression e) {
        if (e instanceof StringLiteralExpr s) return s.getValue();
        // URI 变量：name("id")
        if (e instanceof MethodCallExpr mc && mc.getNameAsString().equals("name") && !mc.getArguments().isEmpty()
                && mc.getArguments().get(0) instanceof StringLiteralExpr s) {
            return "{" + s.getValue() + "}";
        }
        return null;
    }

    private static String resolveVariableString(String name, Node context, int depth) {
        int line = context.getBegin().map(p -> p.line).orElse(Integer.MAX_VALUE);
        // 方法内：调用点之前最近的一次赋值（声明时初始化或之后重新赋值都算）
        com.github.javaparser.ast.body.MethodDeclaration enclosing = context.findAncestor(com.github.javaparser.ast.body.MethodDeclaration.class).orElse(null);
        if (enclosing != null) {
            String best = null;
            int bestLine = -1;
            for (VariableDeclarationExpr decl : enclosing.findAll(VariableDeclarationExpr.class)) {
                for (VariableDeclarator v : decl.getVariables()) {
                    if (!v.getNameAsString().equals(name) || v.getInitializer().isEmpty()) continue;
                    int l = decl.getBegin().map(p -> p.line).orElse(0);
                    if (l >= line || l < bestLine) continue;
                    String s = resolveStringExpr(v.getInitializer().get(), decl, depth + 1);
                    if (s != null) {
                        best = s;
                        bestLine = l;
                    }
                }
            }
            for (AssignExpr assign : enclosing.findAll(AssignExpr.class)) {
                if (!(assign.getTarget() instanceof NameExpr target) || !target.getNameAsString().equals(name)) continue;
                int l = assign.getBegin().map(p -> p.line).orElse(0);
                if (l >= line || l < bestLine) continue;
                String s = resolveStringExpr(assign.getValue(), assign, depth + 1);
                if (s != null) {
                    best = s;
                    bestLine = l;
                }
            }
            if (best != null) return best;
        }
        // 字段：初始化的字面量 / 常量，或 @Value 里带默认值的
        for (var v : fieldDeclarators(context, name)) {
            if (v.getInitializer().isPresent()) {
                String s = resolveStringExpr(v.getInitializer().get(), v, depth + 1);
                if (s != null) return s;
            }
            if (v.getParentNode().filter(p -> p instanceof FieldDeclaration).isPresent()) {
                AnnotationExpr value = annotation((FieldDeclaration) v.getParentNode().get(), "Value");
                String raw = value == null ? null : annotationString(value);
                // @Value("${key:default}")：默认值是静态信号，直接采信；
                // @Value("${key}")：对回项目自己的配置（application.yml 等）；只有配置中心里有、项目配置里没有的解析不出，不猜
                Matcher m = raw == null ? null : PLACEHOLDER_FULL.matcher(raw);
                if (m != null && m.matches()) {
                    String fallback = m.group(2);
                    if (fallback != null && !fallback.trim().isEmpty()) return fallback.trim();
                    if (configValueResolver != null) {
                        String configured = configValueResolver.apply(m.group(1).trim());
                        if (configured != null && !configured.isBlank()) return configured.trim();
                    }
                }
            }
        }
        return null;
    }

    /** 名字为 name 的字段声明（沿嵌套类链往外找）。 */
    private static List<VariableDeclarator> fieldDeclarators(Node context, String name) {
        List<VariableDeclarator> out = new ArrayList<>();
        Node node = context;
        while (node != null) {
            var owner = node.findAncestor(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class);
            if (owner.isEmpty()) break;
            for (FieldDeclaration field : owner.get().getFields()) {
                for (VariableDeclarator v : field.getVariables()) {
                    if (v.getNameAsString().equals(name)) out.add(v);
                }
            }
            node = owner.get();
        }
        return out;
    }

    // ── WebClient / RestClient 链式调用 ──

    /** URL 在 .uri(…) 里的 HTTP 客户端：动词取链上的 .get()/.post()/.method(HttpMethod.X)，baseUrl 取创建客户端时的字面量。 */
    private static final Set<String> FLUENT_HTTP_CLIENT_TYPES = Set.of(
            "org.springframework.web.reactive.function.client.WebClient", "org.springframework.web.client.RestClient");

    private List<Located> httpFluentChains(CompilationUnit cu, MethodDeclaration method) {
        List<Located> out = new ArrayList<>();
        for (MethodCallExpr uriCall : method.findAll(MethodCallExpr.class)) {
            if (!uriCall.getNameAsString().equals("uri") || uriCall.getArguments().isEmpty()) continue;
            // 沿 scope 链往根走：webClient.post().uri("/x") 的根是变量 webClient；离根最近的动词调用生效
            Expression node = uriCall;
            String verb = null;
            while (node instanceof MethodCallExpr mc) {
                String v = chainVerb(mc);
                if (v != null) verb = v;
                node = mc.getScope().orElse(null);
            }
            if (!(node instanceof NameExpr root)) continue;
            String rootType = declaredTypeOf(cu, method, root.getNameAsString());
            if (rootType == null || !FLUENT_HTTP_CLIENT_TYPES.contains(rootType)) continue;
            String target = resolveStringExpr(uriCall.getArgument(0), uriCall, 0);
            if (target == null) continue;
            // 相对路径要接在 baseUrl 后面：baseUrl 是完整 URL（含协议），不能走按路径拼接的 joinPath（它会补前导斜杠，把协议弄坏）
            String url = URL_AUTHORITY.matcher(target).find() ? target
                    : concatUrl(fluentClientBaseUrl(cu, method, root.getNameAsString()), target);
            String host = extractHost(url);
            // 相对路径且没有 baseUrl、或指向 localhost / IP：不是跨服务调用
            if (host == null) continue;
            String verbOrAny = verb == null ? "ANY" : verb;
            out.add(new Located(RpcFacts.OutboundCall.builder().protocol(PROTO_HTTP)
                    .targetMethod(verb == null ? "uri" : verbOrAny.toLowerCase(java.util.Locale.ROOT))
                    .httpMethod(verbOrAny).path(normalizeTemplate(extractPath(url))).targetServiceName(host).build(), uriCall));
        }
        return out;
    }

    /** baseUrl（完整 URL）+ 相对路径；没有 baseUrl 时原样返回相对路径。 */
    private static String concatUrl(String base, String path) {
        if (base == null || base.isBlank()) return path;
        return base.replaceAll("/+$", "") + "/" + path.replaceFirst("^/+", "");
    }

    private static String chainVerb(MethodCallExpr mc) {
        String n = mc.getNameAsString();
        switch (n) {
            case "get": return "GET";
            case "post": return "POST";
            case "put": return "PUT";
            case "delete": return "DELETE";
            case "patch": return "PATCH";
            case "head": return "HEAD";
            default:
                if (n.equals("method")) {
                    for (Expression a : mc.getArguments()) {
                        Matcher mm = Pattern.compile("HttpMethod\\.([A-Z]+)").matcher(a.toString());
                        if (mm.find()) return mm.group(1);
                    }
                }
                return null;
        }
    }

    /** 变量的声明类型全限定名：方法参数、方法内局部变量、所在类的字段（沿嵌套类链）。 */
    private static String declaredTypeOf(CompilationUnit cu, MethodDeclaration method, String name) {
        for (com.github.javaparser.ast.body.Parameter param : method.getParameters()) {
            if (param.getNameAsString().equals(name)) return qualifiedType(cu, param.getType());
        }
        for (VariableDeclarationExpr decl : method.findAll(VariableDeclarationExpr.class)) {
            for (VariableDeclarator v : decl.getVariables()) {
                if (v.getNameAsString().equals(name)) return qualifiedType(cu, v.getType());
            }
        }
        for (VariableDeclarator v : fieldDeclarators(method, name)) return qualifiedType(cu, v.getType());
        return null;
    }

    /** 创建 WebClient / RestClient 时写死的 baseUrl：create("http://svc") 或 builder().baseUrl("http://svc")。 */
    private static String fluentClientBaseUrl(CompilationUnit cu, MethodDeclaration method, String name) {
        VariableDeclarator declarator = null;
        for (VariableDeclarationExpr decl : method.findAll(VariableDeclarationExpr.class)) {
            for (VariableDeclarator v : decl.getVariables()) {
                if (v.getNameAsString().equals(name)) declarator = v;
            }
        }
        if (declarator == null) {
            for (VariableDeclarator v : fieldDeclarators(method, name)) declarator = v;
        }
        if (declarator == null || declarator.getInitializer().isEmpty()) return null;
        // findAll 不含初始化式自身（WebClient.create("…") 整个初始化式就是一个调用），所以自身也要看
        List<MethodCallExpr> initCalls = new ArrayList<>();
        if (declarator.getInitializer().get() instanceof MethodCallExpr rootCall) initCalls.add(rootCall);
        initCalls.addAll(declarator.getInitializer().get().findAll(MethodCallExpr.class));
        for (MethodCallExpr init : initCalls) {
            if (!(init.getNameAsString().equals("create") || init.getNameAsString().equals("baseUrl")) || init.getArguments().isEmpty()) continue;
            String base = resolveStringExpr(init.getArgument(0), init, 0);
            if (base != null) return base;
        }
        return null;
    }

    private static String inferHttpVerb(String targetMethod, MethodCallExpr call) {
        switch (targetMethod) {
            case "postForObject": case "postForEntity": case "postForLocation": case "post": return "POST";
            case "put": return "PUT";
            case "delete": return "DELETE";
            case "patch": return "PATCH";
            case "getForObject": case "getForEntity": case "get": case "head": return targetMethod.equals("head") ? "HEAD" : "GET";
            default: {
                // exchange / execute：从 HttpMethod.XXX 参数推断
                for (Expression a : call.getArguments()) {
                    Matcher mm = Pattern.compile("HttpMethod\\.([A-Z]+)").matcher(a.toString());
                    if (mm.find()) return mm.group(1);
                }
                return "ANY";
            }
        }
    }

    static String extractHost(String url) {
        Matcher m = URL_AUTHORITY.matcher(url);
        if (!m.find()) return null;
        String authority = m.group(1);
        String host = authority.substring(0, Math.max(0, authority.indexOf(':') > 0 ? authority.indexOf(':') : authority.length()));
        // localhost / IP 不是服务名：登记为空，让策略按「无法消歧」处理
        return host.matches("[0-9.]+") || host.equals("localhost") ? null : host;
    }

    static String extractPath(String url) {
        int scheme = url.indexOf("://");
        String rest = scheme >= 0 ? url.substring(scheme + 3) : url;
        int slash = rest.indexOf('/');
        if (slash < 0) return "/";
        String p = rest.substring(slash);
        int q = p.indexOf('?');
        return q >= 0 ? p.substring(0, q) : p;
    }

    /** 路径模板归一化：变量段统一为 {}，去尾斜杠，保留大小写。 */
    static String normalizeTemplate(String path) {
        if (path == null) return "";
        String p = path.trim().replaceAll("\\{[^}]*}", "{}").replaceAll("/:[^/]+", "/{}").replaceAll("/<[^>]+>", "/{}");
        if (p.length() > 1) p = p.replaceAll("/+$", "");
        return p.isEmpty() ? "/" : p;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
