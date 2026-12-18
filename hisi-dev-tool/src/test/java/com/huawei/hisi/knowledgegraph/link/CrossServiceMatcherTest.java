package com.huawei.hisi.knowledgegraph.link;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨服务匹配的边界：重点是「一定要精确匹配」——同名路径不得误连、多候选不替用户挑、
 * 服务名对不上时不冒充推定命中。
 */
@DisplayName("跨服务匹配：精确与推定的边界")
class CrossServiceMatcherTest {

    static final String USER = "C:/p/user-service", PAY = "C:/p/pay-service", ORDER = "C:/p/order-service";

    static CrossServiceMatcher.Endpoint http(String project, String service, String methodNode, String verb, String path) {
        return new CrossServiceMatcher.Endpoint(project, service, "HTTP", project + ":H:" + verb + path, methodNode,
                verb, path, null, "", "", null);
    }

    static CrossServiceMatcher.Endpoint rpc(String project, String service, String methodNode, String signature,
                                            String version, String group) {
        return new CrossServiceMatcher.Endpoint(project, service, "RPC_DUBBO", project + ":RPC_" + signature, methodNode,
                null, null, signature, version, group, null);
    }

    static Map<String, Object> outbound(String project, String caller, String protocol, String iface, String method,
                                        String params, String version, String group, String service, String verb, String path, String topic) {
        Map<String, Object> m = new HashMap<>();
        m.put("projectPath", project);
        m.put("callerMethodNodeId", caller);
        m.put("protocol", protocol);
        m.put("targetInterface", iface);
        m.put("targetMethod", method);
        m.put("paramTypes", params);
        m.put("version", version);
        m.put("group", group);
        m.put("targetServiceName", service);
        m.put("httpMethod", verb);
        m.put("path", path);
        m.put("topic", topic);
        m.put("callLine", "10");
        return m;
    }

    static Map<String, String> services() {
        return Map.of(USER, "user-service", PAY, "pay-service", ORDER, "order-service");
    }

    @Test
    @DisplayName("契约精确：接口全限定名 + 方法 + 参数类型全限定名相等 → EXACT")
    void contractExact() {
        var endpoints = List.of(rpc(PAY, "pay-service", "pay.charge", "com.demo.pay.api.PayApi.charge(java.lang.String,java.math.BigDecimal)", "1.0", "pay"));
        var out = CrossServiceMatcher.match(List.of(outbound(ORDER, "order.place", "DUBBO",
                "com.demo.pay.api.PayApi", "charge", "java.lang.String,java.math.BigDecimal", "1.0", "pay", null, null, null, null)), endpoints, services());

        assertEquals(1, out.size());
        assertEquals(CrossServiceMatcher.EXACT, out.get(0).confidence());
        assertEquals("pay.charge", out.get(0).calleeMethodNodeId());
        assertEquals("pay-service", out.get(0).targetService());
        assertEquals("contract:com.demo.pay.api.PayApi#charge", out.get(0).evidence());
    }

    @Test
    @DisplayName("契约精确：参数类型不同（重载）不得对上；version/group 不同也不得对上")
    void contractMustMatchExactly() {
        var endpoints = List.of(
                rpc(PAY, "pay-service", "pay.charge", "com.demo.pay.api.PayApi.charge(java.lang.String,java.math.BigDecimal)", "1.0", "pay"),
                rpc(PAY, "pay-service", "pay.chargeV2", "com.demo.pay.api.PayApi.charge(java.lang.String,java.math.BigDecimal)", "2.0", "pay"));
        // 参数类型多了/少了 → 不命中
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "DUBBO", "com.demo.pay.api.PayApi", "charge",
                "java.lang.String", "1.0", "pay", null, null, null, null)), endpoints, services()).isEmpty(), "参数类型不同不得对上");
        // version 不同 → 不命中（提供方只有 1.0 和 2.0）
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "DUBBO", "com.demo.pay.api.PayApi", "charge",
                "java.lang.String,java.math.BigDecimal", "1.5", "pay", null, null, null, null)), endpoints, services()).isEmpty(), "version 不同不得对上");
        // 精确的 1.0 → 只命中 1.0 那个，不连带 2.0
        var hit = CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "DUBBO", "com.demo.pay.api.PayApi", "charge",
                "java.lang.String,java.math.BigDecimal", "1.0", "pay", null, null, null, null)), endpoints, services());
        assertEquals(1, hit.size());
        assertEquals("pay.charge", hit.get(0).calleeMethodNodeId());
    }

    @Test
    @DisplayName("HTTP 推定：服务名 + 动词 + 路径模板相等 → INFERRED；路径大小写敏感，变量段形状要一致")
    void httpInferred() {
        var endpoints = List.of(
                http(USER, "user-service", "user.get", "GET", "/uc/users/{}"),
                http(USER, "user-service", "user.search", "GET", "/uc/users/search"),
                http(PAY, "pay-service", "pay.get", "GET", "/pay/users/{}"));
        // Feign 自声明 + RestTemplate 都走这条
        var feign = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.stock", "FEIGN", "com.demo.order.feign.StockClient", "deduct",
                "java.lang.String", "", "", "user-service", "POST", "/stock/deduct", null)), endpoints, services());
        assertTrue(feign.isEmpty(), "提供方没有 POST /stock/deduct，不得连到别的路径");

        var rest = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.rest", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/users/{}", null)), endpoints, services());
        assertEquals(1, rest.size());
        assertEquals(CrossServiceMatcher.INFERRED, rest.get(0).confidence());
        assertEquals("user.get", rest.get(0).calleeMethodNodeId());

        // 同路径但大小写不同 → 不命中（/uc/Users/{} ≠ /uc/users/{}）
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/Users/{}", null)), endpoints, services()).isEmpty(), "路径大小写敏感");
        // 动词不同 → 不命中
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "postForObject", null, "", "",
                "user-service", "POST", "/uc/users/{}", null)), endpoints, services()).isEmpty(), "动词不同不得对上");
        // 模板形状必须逐段一致：/uc/users/{}（变量段）与 /uc/users/search（静态段）不是同一个端点，不得对上
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/users/{}", null)), List.of(endpoints.get(1)), services()).isEmpty(),
                "变量段与静态段不得混连");
        assertEquals(1, CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/users/search", null)), endpoints, services()).size());
    }

    @Test
    @DisplayName("负向用例：user-service 与 pay-service 都有 /users/{} 形状时，调 user-service 不得连到 pay-service")
    void noCrossServiceMismatch() {
        var endpoints = List.of(
                http(USER, "user-service", "user.get", "GET", "/users/{}"),
                http(PAY, "pay-service", "pay.get", "GET", "/users/{}"));
        var hits = CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/users/{}", null)), endpoints, services());
        assertEquals(1, hits.size(), "服务名限定了目标，只能连到 user-service");
        assertEquals("user.get", hits.get(0).calleeMethodNodeId());
        assertEquals("user-service", hits.get(0).targetService());
    }

    @Test
    @DisplayName("多候选：没有服务名可消歧、同路径出现在多个服务 → 全部落库并标 AMBIGUOUS，不挑第一个")
    void ambiguousWhenMultipleProviders() {
        var endpoints = List.of(
                http(USER, "user-service", "user.get", "GET", "/users/{}"),
                http(PAY, "pay-service", "pay.get", "GET", "/users/{}"));
        // 调用方写的服务名在任何项目里都解析不出（Feign name 与 spring.application.name 不一致）
        var hits = CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "user-svc", "GET", "/users/{}", null)), endpoints, services());
        assertEquals(2, hits.size(), "两个提供方都要落库");
        assertTrue(hits.stream().allMatch(h -> CrossServiceMatcher.AMBIGUOUS.equals(h.confidence())), "全部标 AMBIGUOUS");
        assertTrue(hits.get(0).evidence().contains("provider-name-mismatch"), "证据里要说明是按路径猜的：" + hits.get(0).evidence());
    }

    @Test
    @DisplayName("MQ：topic 相等 → EXACT；RabbitMQ 按 routingKey 对上")
    void mqByTopic() {
        var consumer = new CrossServiceMatcher.Endpoint(PAY, "pay-service", "MQ_CONSUMER", PAY + ":MQ:listener", "pay.onOrder",
                null, null, null, "", "", "order-events");
        var hits = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.send", "MQ", null, "send", null, "", "",
                null, null, null, "order-events")), List.of(consumer), services());
        assertEquals(1, hits.size());
        assertEquals(CrossServiceMatcher.EXACT, hits.get(0).confidence());
        assertEquals("topic:order-events", hits.get(0).evidence());

        var rabbitConsumer = new CrossServiceMatcher.Endpoint(PAY, "pay-service", "MQ_CONSUMER", PAY + ":MQ:rabbit", "pay.onRabbit",
                null, null, null, "", "", "order.created");
        var rabbit = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.mq", "MQ", null, "convertAndSend", null, "", "",
                null, null, null, "orders|order.created")), List.of(rabbitConsumer), services());
        assertEquals(1, rabbit.size(), "exchange|routingKey 应按 routingKey 对上消费方");
    }

    @Test
    @DisplayName("同项目的提供方不算跨服务；Feign name 的各种写法归一成服务名")
    void sameProjectAndServiceNameCanonicalization() {
        var endpoints = List.of(http(ORDER, "order-service", "order.self", "GET", "/orders/{}"));
        assertTrue(CrossServiceMatcher.match(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "", "",
                "order-service", "GET", "/orders/{}", null)), endpoints, services()).isEmpty(), "调自己不算跨服务");

        assertEquals("user-service", CrossServiceMatcher.canonicalService("http://user-service:8080/uc"));
        assertEquals("user-service", CrossServiceMatcher.canonicalService("user-service.default.svc.cluster.local"));
        assertEquals("user-service", CrossServiceMatcher.canonicalService("User-Service"));
        assertEquals(null, CrossServiceMatcher.canonicalService("http://localhost:8080/x"), "localhost 不是服务名");
        assertEquals(null, CrossServiceMatcher.canonicalService("http://10.0.0.1/x"), "IP 不是服务名");
    }

    @Test
    @DisplayName("对得上但提供方全是自己项目：selfProvided 标记、不出边（本仓内自调用不落 UNRESOLVED）")
    void selfProvidedWhenOnlyOwnEntriesMatch() {
        // 契约：自己声明 @FeignClient 且自己的 Controller 实现它
        var ownContract = rpc(ORDER, "order-service", "order.self", "com.demo.order.feign.StockClient.deduct(java.lang.String)", "", "");
        var o1 = CrossServiceMatcher.matchWithOutcome(List.of(outbound(ORDER, "o", "FEIGN",
                "com.demo.order.feign.StockClient", "deduct", "java.lang.String", "", "", "order-service", null, null, null)),
                List.of(ownContract), services());
        assertTrue(o1.matches().isEmpty(), "自己的提供方不算跨服务");
        assertTrue(o1.selfProvided()[0], "契约对得上但提供方全是自己 → SELF");

        // 路径：服务名 + 动词 + 路径只命中自己项目的 HTTP 入口
        var ownHttp = http(ORDER, "order-service", "order.get", "GET", "/orders/{}");
        var o2 = CrossServiceMatcher.matchWithOutcome(List.of(outbound(ORDER, "o", "HTTP", null, "getForObject", null, "",
                "", "order-service", "GET", "/orders/{}", null)), List.of(ownHttp), services());
        assertTrue(o2.matches().isEmpty());
        assertTrue(o2.selfProvided()[0], "路径只命中自己 → SELF");

        // MQ：topic 只命中自己项目的消费方
        var ownMq = new CrossServiceMatcher.Endpoint(ORDER, "order-service", "MQ_CONSUMER", ORDER + ":MQ:self", "order.onOwn",
                null, null, null, "", "", "order-events");
        var o3 = CrossServiceMatcher.matchWithOutcome(List.of(outbound(ORDER, "o", "MQ", null, "send", null, "", "",
                null, null, null, "order-events")), List.of(ownMq), services());
        assertTrue(o3.matches().isEmpty());
        assertTrue(o3.selfProvided()[0], "topic 只命中自己 → SELF");

        // 什么都没对上（真正的未解析）不是 SELF
        var o4 = CrossServiceMatcher.matchWithOutcome(List.of(outbound(ORDER, "o", "FEIGN",
                "com.demo.order.feign.StockClient", "deduct", "java.lang.String", "", "", "user-service", null, null, null)),
                List.of(), services());
        assertTrue(o4.matches().isEmpty());
        assertTrue(!o4.selfProvided()[0], "没有候选就不是自调用，仍落 UNRESOLVED");
    }

    @Test
    @DisplayName("Feign 共享 API：接收者是 Feign 客户端、契约类型上溯到父接口后与提供方 Controller 实现的接口精确对上")
    void feignSharedApiExact() {
        // 提供方 user-service 的 Controller 实现 com.demo.api.UserApi；它的 HTTP 入口同时登记了契约签名
        var provider = new CrossServiceMatcher.Endpoint(USER, "user-service", "HTTP", USER + ":H:getUser", "user.getUser",
                "GET", "/uc/users/{}", "com.demo.api.UserApi.getUser(java.lang.Long)", "", "", null);
        var hits = CrossServiceMatcher.match(List.of(outbound(ORDER, "order.place", "FEIGN",
                "com.demo.api.UserApi", "getUser", "java.lang.Long", "", "", "user-service", "GET", "/users/{}", null)),
                List.of(provider), services());
        assertEquals(1, hits.size());
        assertEquals(CrossServiceMatcher.EXACT, hits.get(0).confidence(), "有全限定名契约就是 EXACT，不走推定");
        assertEquals("user.getUser", hits.get(0).calleeMethodNodeId());
    }

    @Test
    @DisplayName("入口没带 microService（契约入口/旧数据）时按项目的 :Service 身份补上：边的 targetService 不为空，HTTP 推定照样能按服务名命中")
    void serviceNameFallsBackToServiceIdentity() {
        // 契约入口只登记了签名，serviceName 为 null
        var provider = new CrossServiceMatcher.Endpoint(USER, null, "FEIGN_CLIENT", USER + ":RPC:getUser", "user.getUser",
                null, null, "com.demo.api.UserApi.getUser(java.lang.Long)", "", "", null);
        var hits = CrossServiceMatcher.match(List.of(outbound(ORDER, "order.place", "FEIGN",
                "com.demo.api.UserApi", "getUser", "java.lang.Long", "", "", "user-service", "GET", "/users/{}", null)),
                List.of(provider), services());
        assertEquals(1, hits.size());
        assertEquals("user-service", hits.get(0).targetService(), "按项目查 :Service 身份补上目标服务");

        // HTTP 入口同样没带服务名：靠 :Service 身份补上后，服务名 + 路径的推定才成立，而不是掉到 AMBIGUOUS
        var anonymousHttp = new CrossServiceMatcher.Endpoint(USER, "", "HTTP", USER + ":H:getUser", "user.getUser",
                "GET", "/uc/users/{}", null, "", "", null);
        var rest = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.rest", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/users/{}", null)), List.of(anonymousHttp), services());
        assertEquals(1, rest.size());
        assertEquals(CrossServiceMatcher.INFERRED, rest.get(0).confidence(), "身份能补上就仍是推定命中，不该降成 AMBIGUOUS");
        assertEquals("user-service", rest.get(0).targetService());

        // 两边都没有服务名：路径逐段相等也只能是 AMBIGUOUS（证据里写明是按路径猜的），不得冒充推定命中
        var guessed = CrossServiceMatcher.match(List.of(outbound(ORDER, "o.rest", "HTTP", null, "getForObject", null, "", "",
                "user-service", "GET", "/uc/users/{}", null)), List.of(anonymousHttp), Map.of());
        assertEquals(1, guessed.size());
        assertEquals(CrossServiceMatcher.AMBIGUOUS, guessed.get(0).confidence());
        assertTrue(guessed.get(0).evidence().contains("provider-name-mismatch"), guessed.get(0).evidence());
    }

    @Test
    @DisplayName("toMap：callLine 统一成数值（边的身份键的一部分）")
    void toMapNormalizesCallLine() {
        var m = new CrossServiceMatcher.Match("a", "b", USER, "FEIGN", CrossServiceMatcher.EXACT, "e", "user-service", "ep", "37");
        assertEquals(37L, CrossServiceMatcher.toMap(m).get("callLine"));
        assertEquals(0L, CrossServiceMatcher.callLineOf(null));
        assertEquals(12L, CrossServiceMatcher.callLineOf(12));
        assertEquals(0L, CrossServiceMatcher.callLineOf("n/a"));
    }
}
