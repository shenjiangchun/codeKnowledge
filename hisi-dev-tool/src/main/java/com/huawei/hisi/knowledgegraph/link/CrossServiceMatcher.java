package com.huawei.hisi.knowledgegraph.link;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 跨服务匹配的纯算法：输入「出站调用 + 提供方契约 + 服务身份」三类事实，输出弱依赖边。不碰数据库，便于单测。
 *
 * <p>分层置信度（每条边都带 confidence + evidence，调用方可按置信度筛）：
 * <ul>
 *   <li>{@code EXACT}——契约类型 + 方法 + 参数类型全限定名逐字相等（Feign 共享 API / Dubbo / gRPC）；MQ 按 topic 相等。</li>
 *   <li>{@code INFERRED}——没有全限定名可对（消费方自声明的 Feign、RestTemplate），按「目标服务名 + HTTP 动词 + 路径模板逐段相等」推定。</li>
 *   <li>{@code AMBIGUOUS}——同上但命中多个提供方（同名路径出现在多个服务）；全部落库并标出，不替用户挑一个。</li>
 * </ul>
 * 没命中的出站调用由调用方建占位节点并落 {@code UNRESOLVED} 边，保证调用链不在代理方法处断掉。
 * 例外是对得上、但提供方入口全在调用方自己项目里的调用（本仓内自调用）：{@link Outcome#selfProvided()} 标出来，
 * 调用方不建占位边——它是项目内的调用，不是没解析出来的跨服务依赖。
 */
public final class CrossServiceMatcher {

    private CrossServiceMatcher() {
    }

    public static final String EXACT = "EXACT";
    public static final String INFERRED = "INFERRED";
    public static final String AMBIGUOUS = "AMBIGUOUS";
    public static final String UNRESOLVED = "UNRESOLVED";

    /** 提供方入口（HTTP / RPC 契约）的匹配视图。 */
    public record Endpoint(String projectPath, String serviceName, String entryType, String entryId,
                           String methodNodeId, String httpMethod, String path, String rpcSignature,
                           String rpcVersion, String rpcGroup, String topic) {
    }

    /** 一条匹配出来的弱依赖边。 */
    public record Match(String callerMethodNodeId, String calleeMethodNodeId, String calleeProjectPath,
                        String protocol, String confidence, String evidence, String targetService,
                        String targetEndpoint, String callLine) {
    }

    /**
     * 对全部出站调用做匹配。
     *
     * @param outbounds 出站调用（属性 Map，键见 Neo4jOutboundCallRepository.findByProjectPaths）
     * @param endpoints 全部已建图项目的提供方入口
     * @param services  projectPath → 服务名
     */
    public record Outcome(List<Match> matches, int[] hitCountPerOutbound, boolean[] selfProvided) {

        public Outcome(List<Match> matches, int[] hitCountPerOutbound) {
            this(matches, hitCountPerOutbound, new boolean[hitCountPerOutbound.length]);
        }
    }

    /**
     * 一条出站调用的匹配结论。{@code SELF}：契约/路径对得上的入口全部在调用方自己的项目里
     * （本仓内自调用——自己声明的 Feign 接口由自己的 Controller 提供），不算跨服务调用，也不该落占位边。
     */
    enum Hit { NONE, SELF, MATCHED }

    public static List<Match> match(List<Map<String, Object>> outbounds, List<Endpoint> endpoints,
                                    Map<String, String> services) {
        return matchWithOutcome(outbounds, endpoints, services).matches();
    }

    /** 匹配并返回每条出站调用命中的目标数（下标与输入对齐）：0 = 没对上，调用方据此建占位边。 */
    public static Outcome matchWithOutcome(List<Map<String, Object>> outbounds, List<Endpoint> endpoints,
                                           Map<String, String> services) {
        // 入口自带的 microService 为空时（契约入口/旧数据）按项目查 :Service 身份，保证每条边都知道目标服务是谁
        List<Endpoint> resolved = new ArrayList<>(endpoints.size());
        for (Endpoint e : endpoints) {
            String name = serviceOf(e, services);
            resolved.add(java.util.Objects.equals(name, e.serviceName()) ? e
                    : new Endpoint(e.projectPath(), name, e.entryType(), e.entryId(), e.methodNodeId(), e.httpMethod(),
                    e.path(), e.rpcSignature(), e.rpcVersion(), e.rpcGroup(), e.topic()));
        }
        endpoints = resolved;

        // ── 索引 ──
        // 精确：接口全限定名.方法(参数类型) → 提供方入口（+version|group 限定 Dubbo）
        Map<String, List<Endpoint>> bySignature = new HashMap<>();
        // 推定：服务名 + " " + 动词 + " " + 路径模板 → 提供方 HTTP 入口
        Map<String, List<Endpoint>> byServicePath = new HashMap<>();
        // MQ：topic → 消费方入口
        Map<String, List<Endpoint>> byTopic = new HashMap<>();
        for (Endpoint e : endpoints) {
            if (e.rpcSignature() != null && !e.rpcSignature().isBlank()) {
                String key = e.rpcSignature() + qualifier(e.rpcVersion(), e.rpcGroup());
                bySignature.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
                // 不带限定的键也登记：消费方没写 version/group 时仍能对上
                bySignature.computeIfAbsent(e.rpcSignature(), k -> new ArrayList<>()).add(e);
            }
            if (e.path() != null && !e.path().isBlank() && e.httpMethod() != null && !"ANY".equals(e.httpMethod())) {
                byServicePath.computeIfAbsent(pathKey(e.serviceName(), e.httpMethod(), e.path()), k -> new ArrayList<>()).add(e);
                // 服务名为空的身份不明的项目：按路径单独索引，留给 AMBIGUOUS 判定
                if (e.serviceName() == null || e.serviceName().isBlank()) {
                    byServicePath.computeIfAbsent(pathKey("", e.httpMethod(), e.path()), k -> new ArrayList<>()).add(e);
                }
            }
            if (e.topic() != null && !e.topic().isBlank()) {
                byTopic.computeIfAbsent(e.topic(), k -> new ArrayList<>()).add(e);
            }
        }

        List<Match> out = new ArrayList<>();
        int[] hits = new int[outbounds.size()];
        boolean[] selfOnly = new boolean[outbounds.size()];
        for (int i = 0; i < outbounds.size(); i++) {
            Map<String, Object> ob = outbounds.get(i);
            String callerId = str(ob.get("callerMethodNodeId"));
            String callerProject = str(ob.get("projectPath"));
            String protocol = str(ob.get("protocol"));
            if (callerId == null || protocol == null) continue;

            int before = out.size();
            switch (protocol) {
                case "FEIGN", "DUBBO", "GRPC" -> {
                    Hit contract = matchContract(out, ob, callerId, callerProject, protocol, bySignature);
                    if (contract != Hit.MATCHED && "FEIGN".equals(protocol)) {
                        // Feign 没有共享 API 契约时退到「服务名 + 动词 + 路径」推定
                        Hit http = matchHttp(out, ob, callerId, callerProject, byServicePath);
                        if (http == Hit.SELF) contract = Hit.SELF;
                        if (http == Hit.MATCHED) {
                            // 推定出来的 Feign 边：协议仍标 FEIGN，便于展示
                            for (int j = before; j < out.size(); j++) {
                                Match m = out.get(j);
                                out.set(j, new Match(m.callerMethodNodeId(), m.calleeMethodNodeId(), m.calleeProjectPath(), "FEIGN",
                                        m.confidence(), m.evidence(), m.targetService(), m.targetEndpoint(), m.callLine()));
                            }
                        }
                    }
                    selfOnly[i] = contract == Hit.SELF;
                }
                case "HTTP" -> selfOnly[i] = matchHttp(out, ob, callerId, callerProject, byServicePath) == Hit.SELF;
                case "MQ" -> selfOnly[i] = matchMq(out, ob, callerId, callerProject, byTopic) == Hit.SELF;
                default -> {
                    // 未知协议：留给出站调用自身的占位边
                }
            }
            hits[i] = out.size() - before;
        }
        return new Outcome(out, hits, selfOnly);
    }

    // ── 契约精确匹配：Feign（有共享 API 时）/ Dubbo / gRPC ──
    private static Hit matchContract(List<Match> out, Map<String, Object> ob, String callerId, String callerProject,
                                     String protocol, Map<String, List<Endpoint>> bySignature) {
        String iface = str(ob.get("targetInterface")), method = str(ob.get("targetMethod"));
        if (iface == null || method == null) return Hit.NONE;
        String params = str(ob.get("paramTypes"));
        String version = str(ob.get("version")), group = str(ob.get("group"));

        List<Endpoint> candidates;
        if (params == null || params.isBlank()) {
            // 参数类型没解析出来：按「接口.方法(」前缀找，方法重载时有多个，全部落库为 AMBIGUOUS
            String prefix = iface + "." + method + "(";
            candidates = bySignature.entrySet().stream().filter(e -> e.getKey().startsWith(prefix))
                    .flatMap(e -> e.getValue().stream()).toList();
        } else {
            String base = iface + "." + method + "(" + params + ")";
            // 消费方明确写了 version/group 时必须精确相等（Dubbo 同一接口多版本并存是常态），不回退到不限定的键；
            // 没写时两个键都能查，由 dedupeByMethod 合并
            String key = (version != null && !version.isBlank()) || (group != null && !group.isBlank())
                    ? base + qualifier(version, group) : base;
            candidates = bySignature.getOrDefault(key, List.of());
            // 不带限定也对不上别的项目时，再看带 version/group 登记的入口（与原匹配口径一致）
            if (crossOnly(candidates, callerProject).isEmpty() && key.equals(base)) {
                List<Endpoint> qualified = bySignature.entrySet().stream().filter(e -> e.getKey().startsWith(base + "|"))
                        .flatMap(e -> e.getValue().stream()).toList();
                if (!qualified.isEmpty()) candidates = qualified;
            }
        }
        // 同一个项目的提供方不算跨服务（本仓内自调用）：只剩它时是 SELF，调用方不建占位边
        List<Endpoint> hits = crossOnly(candidates, callerProject);
        if (hits.isEmpty()) return candidates.isEmpty() ? Hit.NONE : Hit.SELF;
        List<Endpoint> unique = dedupeByMethod(hits);
        String evidence = "contract:" + iface + "#" + method;
        for (Endpoint e : unique) {
            String confidence = unique.size() > 1 ? AMBIGUOUS : EXACT;
            out.add(new Match(callerId, e.methodNodeId(), e.projectPath(), protocol, confidence, evidence,
                    e.serviceName(), iface + "." + method, str(ob.get("callLine"))));
        }
        return Hit.MATCHED;
    }

    // ── HTTP 推定匹配：服务名 + 动词 + 路径模板 ──
    private static Hit matchHttp(List<Match> out, Map<String, Object> ob, String callerId, String callerProject,
                                 Map<String, List<Endpoint>> byServicePath) {
        String targetService = str(ob.get("targetServiceName"));
        String verb = verbOf(str(ob.get("httpMethod")));
        String path = str(ob.get("path"));
        if (path == null || path.isBlank() || verb == null) return Hit.NONE;
        // 没有服务名（URL 是 localhost/IP 或相对路径）：不跨服务，留给调用方自己项目内的解析
        String service = canonicalService(targetService);
        if (service == null) return Hit.NONE;

        // 1) 服务名 + 动词 + 路径全部相等（动词 ANY 匹配任意动词）
        List<Endpoint> named = new ArrayList<>(byServicePath.getOrDefault(pathKey(service, verb, path), List.of()));
        if (named.isEmpty() && "ANY".equals(verb)) {
            byServicePath.forEach((k, v) -> {
                if (k.startsWith(service + " ") && k.endsWith(" " + path)) named.addAll(v);
            });
        }
        boolean byName = !named.isEmpty();
        List<Endpoint> hits = named;
        String evidence = "http:" + service + " " + verb + " " + path;
        if (!byName) {
            // 2) 服务名对不上（Feign name ≠ spring.application.name，或项目没解析出服务名）：只按路径全局找，
            //    命中的提供方服务名与调用方写的名字不一致 → 一律 AMBIGUOUS，证据里记下两个名字
            hits = findByPathOnly(byServicePath, verb, path, callerProject);
            if (hits.isEmpty()) return Hit.NONE;
            evidence = "http:" + service + " " + verb + " " + path + " (provider-name-mismatch)";
        }
        // 候选全是调用方自己项目的入口（按服务名找自己 / 按路径只找到自己）：本仓内自调用，不算跨服务
        List<Endpoint> cross = crossOnly(hits, callerProject);
        if (cross.isEmpty()) return Hit.SELF;

        List<Endpoint> unique = dedupeByMethod(cross);
        // 命中多个提供方，或服务名是靠路径猜出来的，都不算「确定」
        String confidence = unique.size() == 1 && byName ? INFERRED : AMBIGUOUS;
        for (Endpoint e : unique) {
            out.add(new Match(callerId, e.methodNodeId(), e.projectPath(), "HTTP", confidence, evidence,
                    e.serviceName(), verb + " " + path, str(ob.get("callLine"))));
        }
        return Hit.MATCHED;
    }

    private static List<Endpoint> findByPathOnly(Map<String, List<Endpoint>> byServicePath, String verb, String path,
                                                 String callerProject) {
        List<Endpoint> hits = new ArrayList<>();
        byServicePath.forEach((k, v) -> {
            if (!k.endsWith(" " + path)) return;
            String keyVerb = k.contains(" ") ? k.substring(k.indexOf(' ') + 1, k.lastIndexOf(' ')) : "";
            if ("ANY".equals(verb) || "ANY".equals(keyVerb) || verb.equals(keyVerb)) hits.addAll(v);
        });
        return hits;
    }

    // ── MQ：topic 相等 ──
    private static Hit matchMq(List<Match> out, Map<String, Object> ob, String callerId, String callerProject,
                               Map<String, List<Endpoint>> byTopic) {
        String topic = str(ob.get("topic"));
        if (topic == null || topic.isBlank()) return Hit.NONE;
        // RabbitMQ 的 exchange|routingKey：消费方 queues 绑定的 routingKey 能对上即命中
        List<Endpoint> candidates = new ArrayList<>(byTopic.getOrDefault(topic, List.of()));
        if (candidates.isEmpty() && topic.contains("|")) {
            String routingKey = topic.substring(topic.indexOf('|') + 1);
            if (!routingKey.isBlank()) candidates.addAll(byTopic.getOrDefault(routingKey, List.of()));
        }
        List<Endpoint> hits = crossOnly(candidates, callerProject);
        if (hits.isEmpty()) return candidates.isEmpty() ? Hit.NONE : Hit.SELF;
        String evidence = "topic:" + topic;
        for (Endpoint e : dedupeByMethod(hits)) {
            out.add(new Match(callerId, e.methodNodeId(), e.projectPath(), "MQ",
                    hits.size() > 1 ? AMBIGUOUS : EXACT, evidence, e.serviceName(), topic, str(ob.get("callLine"))));
        }
        return Hit.MATCHED;
    }

    // ── 辅助 ──

    /** 去掉调用方自己项目里的入口：同项目的提供方不算跨服务。 */
    private static List<Endpoint> crossOnly(List<Endpoint> endpoints, String callerProject) {
        return endpoints.stream().filter(e -> !e.projectPath().equals(callerProject)).toList();
    }

    /** 提供方入口所属微服务：入口自带的优先，没有时按项目路径查 {@code :Service} 身份。两边都没有返回 null。 */
    private static String serviceOf(Endpoint e, Map<String, String> services) {
        if (e.serviceName() != null && !e.serviceName().isBlank()) return e.serviceName();
        if (services == null || e.projectPath() == null) return null;
        return services.get(e.projectPath());
    }

    /** 同一个提供方方法只出一条边（一个方法可能既是 HTTP 入口又登记了契约）。 */
    private static List<Endpoint> dedupeByMethod(List<Endpoint> hits) {
        Map<String, Endpoint> seen = new java.util.LinkedHashMap<>();
        for (Endpoint e : hits) {
            if (e.methodNodeId() != null) seen.putIfAbsent(e.methodNodeId(), e);
        }
        return new ArrayList<>(seen.values());
    }

    private static String qualifier(String version, String group) {
        boolean hasVersion = version != null && !version.isBlank(), hasGroup = group != null && !group.isBlank();
        return hasVersion || hasGroup ? "|" + (hasVersion ? version : "") + "|" + (hasGroup ? group : "") : "";
    }

    private static String pathKey(String service, String verb, String path) {
        return (service == null ? "" : service.toLowerCase(Locale.ROOT)) + " " + verb + " " + path;
    }

    /** Feign name / URL 主机名 → 规范服务名：去掉协议、端口、k8s 域名后缀（user-service.default.svc → user-service）。 */
    static String canonicalService(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        if (s.isEmpty() || s.equals("localhost") || s.equals("127.0.0.1") || s.equals("0.0.0.0")) return null;
        // k8s：{svc}.{namespace}.svc[.cluster.local]；Spring Cloud 的 name 可以直接写 FQDN
        String[] parts = s.split("\\.");
        if (parts.length >= 3 && (parts[2].equals("svc") || parts[parts.length - 1].equals("local"))) {
            return parts[0];
        }
        // 纯 IP（10.0.0.1 / 10.0.0.1.nip.io 之外的数字点分串）不是服务名
        return s.matches("[0-9.]+") ? null : s;
    }

    private static String verbOf(String v) {
        return v == null || v.isBlank() ? "ANY" : v.trim().toUpperCase(Locale.ROOT);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 供序列化：一条边的属性 Map（写 Neo4j 用）。callLine 统一成数值：它是边的身份键的一部分，不能和占位边的类型不一致。 */
    public static Map<String, Object> toMap(Match m) {
        Map<String, Object> map = new HashMap<>();
        map.put("callerId", m.callerMethodNodeId());
        map.put("calleeId", m.calleeMethodNodeId());
        map.put("protocol", m.protocol());
        map.put("confidence", m.confidence());
        map.put("evidence", m.evidence());
        map.put("targetService", m.targetService());
        map.put("targetEndpoint", m.targetEndpoint());
        map.put("callLine", callLineOf(m.callLine()));
        return map;
    }

    static long callLineOf(Object line) {
        if (line instanceof Number n) return n.longValue();
        if (line == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(line).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
