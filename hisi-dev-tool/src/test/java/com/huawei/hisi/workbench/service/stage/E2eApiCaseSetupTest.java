package com.huawei.hisi.workbench.service.stage;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * api 用例的「前置步骤（先建后用）」（2026-12-20 拍板 D）对着一个本地 HTTP 服务跑：
 * 用例依赖的数据由用例自己造，capture 记下的 id 填进后面的路径 / 请求体；造不出来时用例直接判不通过并说明原因。
 */
class E2eApiCaseSetupTest {

    /** 收到的请求：方法 + 路径（+ 请求体），按先后顺序。 */
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private HttpClient client;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // POST /api/rooms → 201，id 在 data 里；只有名字叫「爆」的才创建失败
        server.createContext("/api/rooms", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if ("POST".equals(exchange.getRequestMethod())) {
                seen.add("POST /api/rooms " + body);
                if (body.contains("爆")) {
                    respond(exchange, 500, "{\"code\":500}");
                } else {
                    respond(exchange, 201, "{\"code\":201,\"data\":{\"id\":42,\"name\":\"E2E\"}}");
                }
            } else {
                seen.add("GET /api/rooms");
                respond(exchange, 200, "[{\"id\":42}]");
            }
        });
        // /api/rooms/{id}：42 存在；POST /api/rooms/42/bookings → 201，id 在顶层
        server.createContext("/api/rooms/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(method + " " + path + (body.isEmpty() ? "" : " " + body));
            if (path.endsWith("/bookings")) {
                respond(exchange, 201, "{\"id\":7,\"roomId\":42}");
            } else if (path.endsWith("/42")) {
                respond(exchange, 200, "{\"id\":42,\"name\":\"E2E\"}");
            } else {
                respond(exchange, 404, "{\"code\":404}");
            }
        });
        server.start();
        port = server.getAddress().getPort();
        client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Map<String, Object> apiCase(String name, String target, String verify) {
        Map<String, Object> testCase = new LinkedHashMap<>();
        testCase.put("type", "api");
        testCase.put("name", name);
        testCase.put("target", target);
        testCase.put("verify", verify);
        return testCase;
    }

    @Test
    void aCaseWithSetupCreatesItsOwnDataAndUsesTheCapturedId() {
        Map<String, Object> testCase = apiCase("查询刚创建的会议室", "GET /api/rooms/{roomId}", "返回 200，响应的 id 与创建时一致");
        testCase.put("setup", List.of(Map.of(
                "target", "POST /api/rooms", "body", "{\"name\":\"E2E-会议室\"}", "capture", "roomId")));

        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of(), message -> { });

        assertEquals(true, result.get("passed"), result.toString());
        assertEquals(200, result.get("status"));
        // 路径变量填的是前置步骤造出来的 id，不是默认的 1
        assertEquals("GET /api/rooms/42", result.get("request"));
        assertEquals(List.of("POST /api/rooms {\"name\":\"E2E-会议室\"}", "GET /api/rooms/42"), List.copyOf(seen));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> setup = (List<Map<String, Object>>) result.get("setup");
        assertEquals(1, setup.size());
        assertEquals(201, setup.get(0).get("status"));
        assertEquals("roomId=42", setup.get(0).get("capture"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void laterStepsAndTheBodyCanReferenceEarlierCaptures() {
        Map<String, Object> testCase = apiCase("给刚建的会议室订一场", "POST /api/rooms/{roomId}/bookings", "返回 201");
        testCase.put("setup", List.of(
                Map.of("target", "POST /api/rooms", "body", "{\"name\":\"E2E-会议室\"}", "capture", "roomId")));
        testCase.put("body", "{\"roomId\":{roomId},\"from\":\"09:00\"}");

        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of());

        assertEquals(true, result.get("passed"), result.toString());
        assertEquals("POST /api/rooms/42/bookings", result.get("request"));
        assertEquals("POST /api/rooms/42/bookings {\"roomId\":42,\"from\":\"09:00\"}", seen.get(seen.size() - 1),
                "请求体里的占位符也换成捕获值");
        // 再加一步带 capture 的前置步骤：顶层 id 也能记下来
        Map<String, Object> twoSteps = apiCase("订两场", "GET /api/rooms/{roomId}", "返回 200");
        twoSteps.put("setup", List.of(
                Map.of("target", "POST /api/rooms", "body", "{\"name\":\"E2E-会议室\"}", "capture", "roomId"),
                Map.of("target", "POST /api/rooms/{roomId}/bookings", "capture", "bookingId")));
        Map<String, Object> second = E2eStage.runCase(client, port, twoSteps, List.of());
        List<Map<String, Object>> setup = (List<Map<String, Object>>) second.get("setup");
        assertEquals("roomId=42", setup.get(0).get("capture"));
        assertEquals("bookingId=7", setup.get(1).get("capture"));
        assertEquals("POST /api/rooms/42/bookings", setup.get(1).get("request"));
    }

    @Test
    void aFailingSetupStepFailsTheCaseWithAReasonAndSendsNothingElse() {
        Map<String, Object> testCase = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        testCase.put("setup", List.of(Map.of(
                "target", "POST /api/rooms", "body", "{\"name\":\"爆\"}", "capture", "roomId")));

        List<String> log = new ArrayList<>();
        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of(), log::add);

        assertEquals(false, result.get("passed"));
        // 原因里带上当时发的请求体和响应：模型据此判断是改实现还是用例的数据不对
        // （2026-12-20 真机：只写「POST /users → 400」，模型跑出工作区去反查平台是怎么发请求的）
        assertEquals("前置步骤未通过：POST /api/rooms，请求体 {\"name\":\"爆\"} → 500，响应 {\"code\":500}（用例依赖的数据没有造出来）",
                result.get("error"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> setup = (List<Map<String, Object>>) result.get("setup");
        assertEquals("{\"name\":\"爆\"}", setup.get(0).get("requestBody"));
        assertEquals("{\"code\":500}", setup.get(0).get("responseBody"));
        assertEquals(1, seen.size(), "数据没造出来，主请求不应该再发");
        assertTrue(log.get(0).contains("前置步骤未通过"), log.toString());
    }

    @Test
    void aFailingSetupStepWithoutABodySaysSo() {
        Map<String, Object> testCase = apiCase("给会议室订一场", "POST /api/rooms/{roomId}/bookings", "返回 201");
        testCase.put("setup", List.of(Map.of("target", "POST /api/rooms/99", "capture", "roomId")));

        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of(), message -> { });

        assertEquals(false, result.get("passed"));
        assertEquals("前置步骤未通过：POST /api/rooms/99，请求体 （空） → 404，响应 {\"code\":404}（用例依赖的数据没有造出来）",
                result.get("error"));
    }

    @Test
    void aSetupStepThatReturnsNoIdCannotFeedACapture() {
        Map<String, Object> testCase = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        // 查询接口返回的是数组，没有 id 可记
        testCase.put("setup", List.of(Map.of("target", "GET /api/rooms", "capture", "roomId")));

        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of(), message -> { });

        assertEquals(false, result.get("passed"));
        assertEquals("前置步骤 GET /api/rooms 的响应里没有 id，capture「roomId」记不下值", result.get("error"));
        // 没走到主请求：没有 status，带 setupFailed——基线对照据此识别「两边都栽在前置步骤上」
        assertNull(result.get("status"));
        assertEquals(true, result.get("setupFailed"));
    }

    @Test
    void withoutSetupPathVariablesStillBecomeOne() {
        Map<String, Object> testCase = apiCase("查询 1 号会议室", "GET /api/rooms/{id}", "返回 200");

        Map<String, Object> result = E2eStage.runCase(client, port, testCase, List.of(), message -> { });

        assertEquals("GET /api/rooms/1", result.get("request"));
        assertEquals(404, result.get("status"));
        assertEquals(false, result.get("passed"));
        assertFalse(result.containsKey("setup"), "没有前置步骤的用例结果里不该出现 setup");
    }

    @Test
    void aSetupPathOutsideTheCodeMappingsIsRejectedBeforeAnyRequest() {
        Map<String, Object> testCase = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        testCase.put("setup", List.of(Map.of("target", "POST /api/unknown", "capture", "roomId")));

        Map<String, Object> result = E2eStage.runCase(client, port, testCase,
                List.of("GET /api/rooms/{id}", "POST /api/rooms"), message -> { });

        assertEquals(false, result.get("passed"));
        assertEquals("setup 步骤的路径不在代码的接口映射中：POST /api/unknown", result.get("error"));
        assertEquals(List.of(), List.copyOf(seen));
    }

    @Test
    void uriPlaceholdersAndMalformedSetupAreReportedNotThrown() {
        Map<String, Object> malformed = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        malformed.put("setup", "POST /api/rooms");
        assertEquals("setup 必须是步骤数组", E2eStage.runCase(client, port, malformed, List.of(), message -> { }).get("error"));

        Map<String, Object> notAnObject = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        notAnObject.put("setup", List.of("POST /api/rooms"));
        assertEquals("setup 的每一步都必须是对象（target / body / capture）",
                E2eStage.runCase(client, port, notAnObject, List.of(), message -> { }).get("error"));

        Map<String, Object> descriptive = apiCase("查询会议室", "GET /api/rooms/{roomId}", "返回 200");
        descriptive.put("setup", List.of(Map.of("target", "创建会议室")));
        assertEquals("setup 步骤的落点格式不对（应形如 POST /api/rooms）：创建会议室",
                E2eStage.runCase(client, port, descriptive, List.of(), message -> { }).get("error"));
    }
}
