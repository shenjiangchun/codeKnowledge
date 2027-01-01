package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.huawei.hisi.knowledgegraph.service.ServiceManifestResolver.ServiceManifest;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jOutboundCallRepository;
import com.huawei.hisi.neo4j.repository.Neo4jServiceNodeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 跨服务事实的落库编排：一个项目建图时，把「服务身份 / RPC 入口契约 / 出站调用」三类事实写进 Neo4j。
 * 全量（{@code KnowledgeGraphBuilder}）与增量（{@code IncrementalKnowledgeGraphBuilder}）两条路径共用。
 *
 * <p>调用顺序固定（Feign 接口可能和调用方不在同一个文件，契约必须先全项目登记完）：
 * {@link #begin} → 每个文件 {@link #collect} → 全部登记完后每个文件 {@link #collectInherited}
 * → 每个文件 {@link #collectOutbound} → {@link #persist}。会话状态全在 {@link Session} 里，本类无状态。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrossServiceFactService {

    private final ServiceManifestResolver manifestResolver;
    private final RpcContractScanner contractScanner;
    private final Neo4jServiceNodeRepository serviceNodeRepository;
    private final Neo4jEntryPointNodeRepository entryPointRepository;
    private final Neo4jOutboundCallRepository outboundCallRepository;
    /** 定位别的项目里的类源文件（共享 API 的父接口）时查图谱用 */
    private final org.springframework.data.neo4j.core.Neo4jClient neo4jClient;

    /** 一次建图的会话状态：清单 + 契约索引 + 出站调用暂存。 */
    public static class Session {
        final String projectPath;
        final ServiceManifest manifest;
        final RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        final List<RpcFacts.OutboundCall> outboundCalls = new ArrayList<>();
        /** 实现类从父接口继承来的 HTTP 入口（共享 API 写法），与主流程的入口点合并后一起保存 */
        final List<com.huawei.hisi.neo4j.model.EntryPointNode> inheritedEntries = new ArrayList<>();
        java.util.function.BiFunction<String, MethodDeclaration, String> nodeIdOf;

        Session(String projectPath, ServiceManifest manifest) {
            this.projectPath = projectPath;
            this.manifest = manifest;
        }
    }

    private static final Map<String, String> PROTOCOL_ENTRY_TYPE = Map.of(
            RpcContractScanner.PROTO_DUBBO, "RPC_DUBBO",
            RpcContractScanner.PROTO_GRPC, "RPC_GRPC",
            RpcContractScanner.PROTO_FEIGN, "FEIGN_CLIENT");

    /** 开始一次建图：解析服务清单，绑定类型求解器。 */
    public Session begin(String projectPath, CombinedTypeSolver solver,
                         BiFunction<String, MethodDeclaration, String> methodNodeIdOf) {
        ServiceManifest manifest = manifestResolver.resolve(V8Identity.javaPath(projectPath));
        Session session = new Session(projectPath, manifest);
        session.nodeIdOf = methodNodeIdOf;
        sessionProjectPath.set(projectPath);
        contractScanner.bind(solver, methodNodeIdOf, projectPath, this::locateExternalSource, key -> {
            Map<String, String> props = manifest.getFlatProperties();
            return props == null ? null : props.get(key.toLowerCase(java.util.Locale.ROOT));
        });
        log.info("[XService] project={} serviceName={} (source={}) contextPath={} configs={}",
                projectPath, manifest.getServiceName(), manifest.getSource(), manifest.getContextPath(), manifest.getSources());
        return session;
    }

    /**
     * 每轮建图（全量/增量）开始、拿到 generationSemaphore 之后调用：清空跨轮静态类声明注册表
     * 与扫描器临时缓存（2026-12-30 L1 内存泄漏修复——此前只增不减，跨轮累积全项目 AST）。
     */
    public void beginBuildScope() {
        RpcContractScanner.ContractIndex.clearGlobal();
        contractScanner.clearPerBuildCaches();
    }

    /**
     * 本项目没有的类在别的项目里的源文件：优先查图谱里 `:Class` 节点的 filePath（纯常量类没有方法，只有 `:Class` 节点），
     * 找不到再回退查 `:Method` 节点的 filePath（兼容未建 `:Class` 的历史图谱）。
     * 图谱是持久的，所以后端重启后只重建实现方或消费方，也还能找到共享 API / 常量仓库里的源文件。
     */
    java.nio.file.Path locateExternalSource(String fqn) {
        if (fqn == null || fqn.isBlank()) return null;
        int lastDot = fqn.lastIndexOf('.');
        // 嵌套类在图里的 className 有「外部类.内部类」「外部类$内部类」以及外层类三种可能
        String nested = lastDot > 0 ? fqn.substring(0, lastDot) + "$" + fqn.substring(lastDot + 1) : fqn;
        String outer = lastDot > 0 ? fqn.substring(0, lastDot) : fqn;
        try {
            String projectPath = sessionProjectPath.get();
            String safeProject = projectPath == null ? "" : projectPath;
            Object filePath = neo4jClient.query("""
                            MATCH (c:Class)
                            WHERE c.filePath IS NOT NULL
                              AND (c.className = $fqn OR c.className = $nested OR c.className = $outer)
                            RETURN c.filePath AS filePath
                            ORDER BY CASE WHEN c.projectPath <> $project THEN 0 ELSE 1 END
                            LIMIT 1
                            """)
                    .bind(safeProject).to("project").bind(fqn).to("fqn").bind(nested).to("nested").bind(outer).to("outer")
                    .fetch().one().map(r -> r.get("filePath")).orElse(null);
            if (filePath == null) {
                filePath = neo4jClient.query("""
                                MATCH (m:Method)
                                WHERE m.projectPath <> $project AND m.filePath IS NOT NULL
                                  AND (m.className = $fqn OR m.className = $nested)
                                RETURN m.filePath AS filePath LIMIT 1
                                """)
                        .bind(safeProject).to("project").bind(fqn).to("fqn").bind(nested).to("nested")
                        .fetch().one().map(r -> r.get("filePath")).orElse(null);
            }
            return filePath == null ? null : V8Identity.javaPathOfStored(String.valueOf(filePath));
        } catch (Exception e) {
            log.debug("[XService] 定位 {} 的外部源文件失败: {}", fqn, e.getMessage());
            return null;
        }
    }

    /** 当前正在建图的项目路径（定位器排除本项目用；建图串行，同一时间只有一个）。 */
    private final ThreadLocal<String> sessionProjectPath = new ThreadLocal<>();

    /** 阶段一：登记这个文件里的契约接口/实现类。 */
    public void collect(Session session, CompilationUnit cu, String filePath) {
        try {
            contractScanner.collectContracts(cu, session.projectPath, filePath, session.index);
        } catch (Exception e) {
            log.warn("[XService] 契约登记失败 {}: {}", filePath, e.getMessage());
        }
    }

    /** 阶段一收尾：把父接口上的方法并入 Feign 契约。全部文件 collect 完之后对每个文件各调一次。 */
    public void collectInherited(Session session, CompilationUnit cu, String filePath) {
        try {
            contractScanner.collectInheritedFeignContracts(cu, session.projectPath, filePath, session.index);
        } catch (Exception e) {
            log.warn("[XService] 继承契约登记失败 {}: {}", filePath, e.getMessage());
        }
        // 实现共享 API 的 Controller：补上从父接口继承的 HTTP 入口
        try {
            session.inheritedEntries.addAll(contractScanner.inheritedHttpEntries(
                    cu, session.projectPath, filePath, session.nodeIdOf, session.index));
        } catch (Exception e) {
            log.warn("[XService] 继承 HTTP 入口补全失败 {}: {}", filePath, e.getMessage());
        }
    }

    /**
     * 阶段一收尾（2026-12-30 合并全量解析）：Feign 继承契约解析一次 + 只对「含父类型的类」的编译单元
     * 补继承 HTTP 入口。取代此前对全部文件各调一次 {@link #collectInherited} 的写法——那要求把整个项目
     * 的编译单元全部留在内存里（xsAllUnits），是单仓内存峰值的大头之一。
     */
    public void finishCollect(Session session, List<CompilationUnit> inheritedUnits) {
        try {
            contractScanner.collectInheritedFeignContracts(null, session.projectPath, "inherited", session.index);
        } catch (Exception e) {
            log.warn("[XService] 继承契约登记失败: {}", e.getMessage());
        }
        if (inheritedUnits == null) {
            return;
        }
        for (CompilationUnit cu : inheritedUnits) {
            try {
                session.inheritedEntries.addAll(contractScanner.inheritedHttpEntries(
                        cu, session.projectPath, "inherited", session.nodeIdOf, session.index));
            } catch (Exception e) {
                log.warn("[XService] 继承 HTTP 入口补全失败: {}", e.getMessage());
            }
        }
    }

    /** 供保存入口点前合并：实现类继承来的 HTTP 入口（已补服务身份与路径属性）。 */
    public List<com.huawei.hisi.neo4j.model.EntryPointNode> inheritedEntries(Session session) {
        annotateEntryPoints(session.inheritedEntries, session);
        return session.inheritedEntries;
    }

    /**
     * 阶段二：解析这个文件的出站调用，暂存到会话。
     *
     * @param methodNodeIdOf 由「类全限定名 + 方法声明」算出与 Method 节点一致的 nodeId
     */
    public void collectOutbound(Session session, CompilationUnit cu,
                                BiFunction<String, MethodDeclaration, String> methodNodeIdOf) {
        try {
            session.outboundCalls.addAll(
                    contractScanner.scanOutbound(cu, session.projectPath, methodNodeIdOf, session.index));
        } catch (Exception e) {
            log.warn("[XService] 出站扫描失败: {}", e.getMessage());
        }
    }

    /** 把会话期间累积的服务身份 / 契约入口 / 出站调用写进 Neo4j。 */
    public void persist(Session session) {
        String projectPath = session.projectPath;
        ServiceManifest m = session.manifest;

        // 1) 服务身份（:Service，一个项目一行）
        Map<String, Object> svc = new LinkedHashMap<>();
        svc.put("serviceId", projectPath);
        svc.put("serviceName", m.getServiceName());
        svc.put("projectPath", projectPath);
        svc.put("nameSource", m.getSource());
        svc.put("contextPath", m.getContextPath());
        svc.put("protocols", String.join(",", session.index.interfaceProtocol.values().stream().distinct().sorted().toList()));
        serviceNodeRepository.mergeAll(List.of(svc));

        // 2) RPC 契约 → EntryPoint（与 HTTP 入口同类节点，匹配策略只读一类节点）。
        //    一个签名键只落一条：提供方契约优先，其次是消费侧继承来的 Feign 契约
        List<Map<String, Object>> entries = new ArrayList<>();
        session.index.bySignature.values().forEach(c -> entries.add(entryMap(session, c)));
        if (!entries.isEmpty()) {
            entryPointRepository.mergeAll(entries);
        }

        // 3) 出站调用
        if (!session.outboundCalls.isEmpty()) {
            outboundCallRepository.mergeAll(session.outboundCalls.stream().map(CrossServiceFactService::outboundMap).toList());
        }
        log.info("[XService] 落库: service={} rpcContractEntries={} outboundCalls={}",
                m.getServiceName(), entries.size(), session.outboundCalls.size());
        sessionProjectPath.remove();
    }

    /**
     * 给全部入口点补所属微服务名（microService），并给 HTTP / FEIGN_CLIENT / MQ_CONSUMER 补跨服务匹配属性：
     * 拆出 httpMethod 与 path（变量段归一成 {}，保留大小写）、拼上提供方的 context-path。
     * 现有的 entryKey 仍按原样保留，老查询不受影响。
     */
    public void annotateEntryPoints(List<com.huawei.hisi.neo4j.model.EntryPointNode> entryPoints, Session session) {
        String serviceName = session.manifest.getServiceName();
        String contextPath = session.manifest.getContextPath();
        for (com.huawei.hisi.neo4j.model.EntryPointNode e : entryPoints) {
            e.setMicroService(serviceName);
            boolean http = com.huawei.hisi.neo4j.model.EntryPointNode.TYPE_HTTP.equals(e.getEntryType());
            boolean feign = com.huawei.hisi.neo4j.model.EntryPointNode.TYPE_FEIGN_CLIENT.equals(e.getEntryType());
            if (com.huawei.hisi.neo4j.model.EntryPointNode.TYPE_MQ_CONSUMER.equals(e.getEntryType())) {
                // entryKey 形如 "MQ:com.x.Listener:onOrder:order-events"：topic 是最后一个冒号之后的部分
                String key = e.getEntryKey() == null ? "" : e.getEntryKey();
                int c = key.lastIndexOf(':');
                e.setTopic(c >= 0 && c < key.length() - 1 ? key.substring(c + 1).trim() : null);
                continue;
            }
            if (!http && !feign) continue;
            // entryKey 形如 "GET /users/{id}"（Feign 为 "svc|GET /users/{id}"）
            String key = e.getEntryKey() == null ? "" : e.getEntryKey();
            int bar = feign ? key.indexOf('|') : -1;
            if (bar >= 0) key = key.substring(bar + 1);
            int space = key.indexOf(' ');
            String verb = space > 0 ? key.substring(0, space).trim().toUpperCase() : "ANY";
            String path = RpcContractScanner.normalizeTemplate(space > 0 ? key.substring(space + 1) : key);
            e.setHttpMethod(verb);
            // 提供方入口的对外路径 = context-path + 服务内路径；Feign 客户端入口是调用方视角，不拼
            e.setPath(http && contextPath != null && !contextPath.isEmpty()
                    ? RpcContractScanner.joinPath(contextPath, path) : path);
        }
    }

    private static Map<String, Object> entryMap(Session session, RpcFacts.RpcContract c) {
        String signature = c.getRpcSignature();
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("entryId", c.getProjectPath() + ":RPC_" + signature);
        e.put("entryType", PROTOCOL_ENTRY_TYPE.getOrDefault(c.getProtocol(), "RPC"));
        e.put("entryKey", c.getProtocol() + ":" + signature);
        e.put("entryInfo", null);
        e.put("methodNodeId", c.getMethodNodeId());
        e.put("projectPath", c.getProjectPath());
        // 所属微服务写 microService；serviceName 是日志服务分组的语义（LogCloudServiceImpl 在用），不能混
        e.put("microService", session.manifest.getServiceName());
        e.put("language", "java");
        e.put("interfaceName", c.getInterfaceName());
        e.put("rpcSignature", signature);
        e.put("rpcVersion", nz(c.getVersion()));
        e.put("rpcGroup", nz(c.getGroup()));
        // 提供方契约是真实端点（不是接口上的映射声明）
        e.put("interfaceDeclared", false);
        return e;
    }

    private static Map<String, Object> outboundMap(RpcFacts.OutboundCall o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("outboundId", o.getOutboundId());
        m.put("projectPath", o.getProjectPath());
        m.put("callerMethodNodeId", o.getCallerMethodNodeId());
        m.put("callerClassName", o.getCallerClassName());
        m.put("callerMethodName", o.getCallerMethodName());
        m.put("protocol", o.getProtocol());
        m.put("targetInterface", o.getTargetInterface());
        m.put("targetMethod", o.getTargetMethod());
        m.put("paramTypes", o.getParamTypes());
        m.put("version", nz(o.getVersion()));
        m.put("group", nz(o.getGroup()));
        m.put("targetServiceName", o.getTargetServiceName());
        m.put("httpMethod", nz(o.getHttpMethod()));
        m.put("path", nz(o.getPath()));
        m.put("topic", nz(o.getTopic()));
        m.put("callLine", nz(o.getCallLine()));
        m.put("evidence", nz(o.getEvidence()));
        return m;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
