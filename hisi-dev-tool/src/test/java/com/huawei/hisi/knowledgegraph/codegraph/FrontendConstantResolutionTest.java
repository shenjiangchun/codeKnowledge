package com.huawei.hisi.knowledgegraph.codegraph;

import com.huawei.hisi.neo4j.model.ApiClientNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 前端 URI 常量与调用方形态：axios/http/api 调用、配置对象风格、.jsx/.tsx 文件、
 * 同文件/跨文件（import 追踪）/@ 别名常量、拼接与模板字面量。
 */
@DisplayName("前端 URI 常量解析与调用方形态")
class FrontendConstantResolutionTest {

    private final FrontendAstParser parser = new FrontendAstParser();

    @Test
    @DisplayName("同文件常量 + 拼接 + 模板字面量里的常量替换")
    void sameFileConstantsResolved() {
        String source = """
            const API_BASE = '/v2/requirement';
            const USER_URL = API_BASE + '/users';

            export const listUsers = () => request.get(`${USER_URL}/${id}`)
            export const removeUser = (id: string) => axios.delete(USER_URL + '/' + id)
            export const countUsers = () => api.get(USER_URL)
            """;
        var result = parser.parseSource(source, "/proj", "api/users.ts");
        List<String> urls = result.apiClients().stream().map(ApiClientNode::getUrl).toList();
        assertThat(urls).containsExactlyInAnyOrder(
                "/v2/requirement/users/${id}",
                "/v2/requirement/users/" + "${id}",
                "/v2/requirement/users");
        assertThat(result.apiClients()).allSatisfy(c -> assertThat(c.getMethod()).isIn("GET", "DELETE"));
    }

    @Test
    @DisplayName("配置对象风格 request({ url: '…', method: 'post' }) 提取")
    void configObjectStyleExtracted() {
        String source = """
            export const create = (body) => request({ url: '/v2/projects', method: 'post', data: body })
            """;
        var result = parser.parseSource(source, "/proj", "api/projects.ts");
        assertThat(result.apiClients()).hasSize(1);
        assertThat(result.apiClients().get(0).getMethod()).isEqualTo("POST");
        assertThat(result.apiClients().get(0).getUrl()).isEqualTo("/v2/projects");
    }

    @Test
    @DisplayName("跨文件常量：import { X } 与 import * as R，相对路径与 @/ 别名")
    void importedConstantsResolved(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("src/constants"));
        Files.createDirectories(tempDir.resolve("src/api"));
        Files.writeString(tempDir.resolve("src/constants/routes.ts"),
                "export const USER_LIST = '/v2/users';\nexport const ORDER_PREFIX = '/v2/orders';\n");
        Files.writeString(tempDir.resolve("src/api/useUsers.ts"), """
            import { USER_LIST } from '@/constants/routes';
            import * as R from '../constants/routes';

            export const a = () => request.get(USER_LIST)
            export const b = () => http.post(R.ORDER_PREFIX + '/create')
            """);
        Files.writeString(tempDir.resolve("src/api/plain.jsx"),
                "export const c = () => api.get('/jsx-endpoint')\n");

        var result = parser.parseDirectory(tempDir.toString(), "/fe");
        List<String> urls = result.apiClients().stream().map(ApiClientNode::getUrl).toList();
        assertThat(urls).containsExactlyInAnyOrder(
                "/v2/users",
                "/v2/orders/create",
                "/jsx-endpoint");
    }

    @Test
    @DisplayName("解不出的标识符保持原样，不改写")
    void unresolvedIdentifierKept() {
        String source = """
            export const f = (url: string) => request.get(url)
            """;
        var result = parser.parseSource(source, "/proj", "api/f.ts");
        assertThat(result.apiClients()).hasSize(1);
        assertThat(result.apiClients().get(0).getUrl()).isEqualTo("url");
    }
}
