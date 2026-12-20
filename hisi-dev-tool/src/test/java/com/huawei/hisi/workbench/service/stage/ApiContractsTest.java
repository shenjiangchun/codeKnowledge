package com.huawei.hisi.workbench.service.stage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 阶段读到的「接口契约参考」（2026-12-20 拍板 D）：README 里写明的接口行为、现有测试里的调用与状态码断言。
 */
class ApiContractsTest {

    @TempDir
    Path project;

    private void write(String relative, String content) throws IOException {
        Path file = project.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    @Test
    void readmeLinesThatNameAMethodAndAPathBecomeContractLines() throws Exception {
        write("README.md", """
                # 图书管理

                一个简单的图书管理服务。

                | 功能 | 方法 | 路径 | 说明 |
                | --- | --- | --- | --- |
                | 创建图书 | POST | /api/books | 返回 201 与新建的图书 |
                | 查询图书 | GET /api/books/{id} | 200；不存在返回 404 |

                ## 约定

                - `DELETE /api/books/{id}`：删除图书，返回 204
                - 分页参数：page 从 1 开始
                - 文档地址见 https://example.com/help 和 and/or 之类的写法

                ```bash
                curl -X POST http://localhost:8080/api/books -d '{"name":"x"}'
                ```
                """);

        List<String> lines = ApiContracts.readmeLines(project);

        // 表格行、列表项、curl 示例都算；没有方法的行、纯文字不算
        assertEquals(4, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("POST | /api/books"), lines.get(0));
        assertTrue(lines.get(1).contains("GET /api/books/{id}"), lines.get(1));
        assertTrue(lines.get(2).contains("DELETE /api/books/{id}"), lines.get(2));
        assertTrue(lines.get(3).contains("curl -X POST http://localhost:8080/api/books"), lines.get(3));
        assertTrue(lines.stream().noneMatch(l -> l.contains("分页参数")), lines.toString());
    }

    @Test
    void existingTestsGiveEachRequestItsStatusAssertion() throws Exception {
        write("src/test/java/demo/BookControllerTest.java", """
                package demo;

                class BookControllerTest {
                    @Test
                    void create_returns201() {
                        mockMvc.perform(post("/api/books").contentType(APPLICATION_JSON).content("{}"))
                                .andExpect(status().isCreated());
                    }

                    @Test
                    void getMissing_returns404() {
                        mockMvc.perform(get("/api/books/{id}", 1)).andExpect(status().isNotFound());
                    }

                    @Test
                    void list_isOk() {
                        ResponseEntity<String> response = restTemplate.getForEntity("/api/books", String.class);
                        assertEquals(HttpStatus.OK, response.getStatusCode());
                    }

                    @Test
                    void lookupById_usesRepo() {
                        Map<String, Object> cache = Map.of();
                        cache.get("x");
                        service.find(1);
                    }
                }
                """);
        write("src/main/java/demo/BookController.java", """
                package demo;
                class BookController {
                    void x() { repo.get("/not-a-test"); }
                }
                """);

        List<String> lines = ApiContracts.testLines(project);

        assertEquals(List.of(
                "BookControllerTest#create_returns201：POST /api/books → 201",
                "BookControllerTest#getMissing_returns404：GET /api/books/{id} → 404",
                "BookControllerTest#list_isOk：GET /api/books → 200"), lines);
    }

    @Test
    void aRequestWithoutAStatusAssertionIsStillListedAndSaysSo() throws Exception {
        write("src/test/java/demo/PlainTest.java", """
                class PlainTest {
                    @Test
                    void callsTheEndpoint() {
                        mockMvc.perform(get("/api/health"));
                    }
                }
                """);

        assertEquals(List.of("PlainTest#callsTheEndpoint：GET /api/health（未断言状态码）"), ApiContracts.testLines(project));
    }

    @Test
    void aProjectWithoutReadmeOrTestsYieldsNothing() {
        assertTrue(ApiContracts.collect(project).isEmpty());
    }
}
