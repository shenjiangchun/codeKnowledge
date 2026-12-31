package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能体配置的体验补全（v7.0）：新建时插件名单一并落库（此前被静默丢弃）、
 * 插件名单可读（编辑回显）、修改时 runtimeId 空串 = 改回平台内置运行时（原先 500）。
 */
class AgentControllerPluginsTest {

    private AgentRepository agentRepository;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT, instructions TEXT,
                    model TEXT, skills TEXT, access TEXT, runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    plugins TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT, status TEXT, created_at INTEGER DEFAULT 0)")) {
            jdbc.execute(ddl);
        }
        agentRepository = new AgentRepository(jdbc);
        controller = new AgentController(agentRepository, new UserRepository(jdbc), new ObjectMapper(),
                new com.huawei.hisi.repository.RuntimeRepository(jdbc));
    }

    private MockHttpServletRequest request(String username, boolean admin) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, admin ? "ADMIN" : "MEMBER"));
        return req;
    }

    private AgentRepository.Agent createAgent(String owner, boolean withPlugins) {
        ApiResponse<AgentRepository.Agent> resp = controller.create(request(owner, false), Map.of(
                "name", "代码助手", "access", "OWNER",
                "plugins", withPlugins ? List.of("检索增强", "评审清单") : List.of()));
        assertEquals(200, resp.getCode());
        return resp.getData();
    }

    @Test
    @DisplayName("新建时带的插件名单落库，并可通过读接口回显")
    void pluginsPersistOnCreateAndReadable() {
        AgentRepository.Agent agent = createAgent("alice", true);
        assertEquals(List.of("检索增强", "评审清单"), agentRepository.pluginNames(agent.id()), "不再静默丢弃");
        ApiResponse<List<String>> read = controller.pluginsOf(agent.id());
        assertEquals(200, read.getCode());
        assertEquals(List.of("检索增强", "评审清单"), read.getData());
    }

    @Test
    @DisplayName("修改：runtimeId 缺省不改、空串改回平台内置、非数字 400")
    void runtimeIdUpdateSemantics() {
        AgentRepository.Agent agent = createAgent("alice", false);
        ApiResponse<AgentRepository.Agent> bound = controller.update(request("alice", false), agent.id(),
                Map.of("runtimeId", "5"));
        assertEquals(5L, bound.getData().runtimeId());

        ApiResponse<AgentRepository.Agent> untouched = controller.update(request("alice", false), agent.id(),
                Map.of("name", "改名"));
        assertEquals(5L, untouched.getData().runtimeId(), "缺省不改");
        assertEquals("改名", untouched.getData().name());

        ApiResponse<AgentRepository.Agent> cleared = controller.update(request("alice", false), agent.id(),
                Map.of("runtimeId", ""));
        assertEquals(200, cleared.getCode());
        assertNull(cleared.getData().runtimeId(), "空串 = 改回平台内置运行时");

        assertEquals(400, controller.update(request("alice", false), agent.id(),
                Map.of("runtimeId", "abc")).getCode());
    }

    @Test
    @DisplayName("非所有者不能改、不能读不存在的 agent 的插件")
    void ownershipRules() {
        AgentRepository.Agent agent = createAgent("alice", false);
        assertEquals(403, controller.update(request("bob", false), agent.id(), Map.of("name", "越权")).getCode());
        assertEquals(200, controller.update(request("root", true), agent.id(), Map.of("name", "管理员可改")).getCode());
        assertEquals(404, controller.pluginsOf(999L).getCode());
    }

    @Test
    @DisplayName("model 校验（D9）：未知模型创建/修改均 400；留空（默认）或平台已配置模型可通过")
    void modelValidation() {
        com.huawei.hisi.piagent.PiAgentProperties props = new com.huawei.hisi.piagent.PiAgentProperties();
        props.setModelId("HISI-Qwen3.8-27B");
        props.getFallback().setModels(List.of("deepseek-v4-pro-cc"));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "piAgentProperties", props);

        ApiResponse<AgentRepository.Agent> bad = controller.create(request("alice", false),
                Map.of("name", "坏模型", "access", "OWNER", "model", "GLM-4.7-Flash"));
        assertEquals(400, bad.getCode());
        assertTrue(bad.getMessage().contains("不支持的模型"));

        ApiResponse<AgentRepository.Agent> blank = controller.create(request("alice", false),
                Map.of("name", "默认模型", "access", "OWNER", "model", "   "));
        assertEquals(200, blank.getCode());
        assertNull(blank.getData().model(), "空白归一为 null（走平台默认）");

        ApiResponse<AgentRepository.Agent> ok = controller.create(request("alice", false),
                Map.of("name", "合法模型", "access", "OWNER", "model", "HISI-Qwen3.8-27B"));
        assertEquals(200, ok.getCode());
        assertEquals("HISI-Qwen3.8-27B", ok.getData().model());

        assertEquals(400, controller.update(request("alice", false), ok.getData().id(),
                Map.of("model", "GLM-4.7-Flash")).getCode());
        assertEquals(200, controller.update(request("alice", false), ok.getData().id(),
                Map.of("model", "deepseek-v4-pro-cc")).getCode());
        ApiResponse<AgentRepository.Agent> cleared = controller.update(request("alice", false), ok.getData().id(),
                Map.of("model", ""));
        assertEquals(200, cleared.getCode());
        assertNull(cleared.getData().model());
    }
}
