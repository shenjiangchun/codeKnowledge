package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 团队通讯录（v7.0 体验补全）：成员/负责人选择器数据源——用户名子串、精确 id、
 * 通配符转义、禁用账号不出、待激活排在后面、列裁剪、未登录 401。
 */
class PeopleControllerTest {

    private JdbcTemplate jdbc;
    private UserRepository userRepository;
    private PeopleController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT,
                    role TEXT, status TEXT, created_at INTEGER DEFAULT 0, updated_at INTEGER,
                    invite_token TEXT, invite_expires_at INTEGER, invite_project_id TEXT)
                """);
        userRepository = new UserRepository(jdbc);
        userRepository.save("root", "x", "ADMIN");          // 1
        userRepository.save("alice", "x", "MEMBER");        // 2
        userRepository.save("bob", "x", "MEMBER");          // 3
        userRepository.save("alice2", "x", "MEMBER");       // 4
        userRepository.saveInvited("carol", "MEMBER", "h", 0L, null);   // 5 待激活
        Long dave = userRepository.save("dave", "x", "MEMBER").id();    // 6 随后禁用
        userRepository.setStatus(dave, "DISABLED");
        userRepository.save("under_score", "x", "MEMBER");
        userRepository.save("underXscore", "x", "MEMBER");
        controller = new PeopleController(userRepository);
    }

    private MockHttpServletRequest request(boolean loggedIn) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (loggedIn) {
            req.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        }
        return req;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> search(boolean loggedIn, String q, Integer limit) {
        ApiResponse<List<Map<String, Object>>> resp = controller.search(request(loggedIn), q, limit, null);
        assertEquals(200, resp.getCode());
        return resp.getData();
    }

    private static List<String> names(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> (String) r.get("username")).toList();
    }

    @Test
    @DisplayName("空关键字：已激活优先、按用户名排序、不含禁用账号、不出口令列")
    void emptyQueryListsActiveDirectory() {
        List<Map<String, Object>> rows = search(true, null, null);
        assertEquals(List.of("alice", "alice2", "bob", "root", "underXscore", "under_score", "carol"), names(rows));
        assertEquals(5, rows.get(0).size(), "只出 id/username/displayName/role/status 五列");
        assertFalse(rows.get(0).containsKey("password"));
        assertFalse(rows.get(0).containsKey("createdAt"));
        assertFalse(names(rows).contains("dave"), "禁用账号不进通讯录");
    }

    @Test
    @DisplayName("姓名（2026-12-15）：搜索也能按姓名匹配；行里带 displayName；/names 批量换姓名，没填的不出现")
    void displayNameIsSearchedAndResolved() {
        // 这张精简表原本没有姓名列：没补列时照常工作、姓名为空
        assertEquals("", search(true, "ali", null).get(0).get("displayName"));
        jdbc.execute("ALTER TABLE sys_user ADD COLUMN display_name TEXT");
        assertTrue(userRepository.setDisplayName(2L, "赵雷"));
        assertTrue(userRepository.setDisplayName(3L, " 钱一 "));
        assertTrue(userRepository.setDisplayName(1L, "   "), "纯空白等于清空");

        List<Map<String, Object>> rows = search(true, "赵", null);
        assertEquals(List.of("alice"), names(rows), "按姓名搜得到人（表里用户名是 alice）");
        assertEquals("赵雷", rows.get(0).get("displayName"));
        assertEquals(List.of("bob"), names(search(true, "一", null)), "姓名里的字也能搜到");
        assertEquals("钱一", search(true, "bob", null).get(0).get("displayName"), "首尾空白已去掉");
        assertEquals("", search(true, "root", null).get(0).get("displayName"), "纯空白保存后为空");
        assertEquals(List.of(), names(search(true, "%", null)), "姓名列同样转义通配符");

        @SuppressWarnings("unchecked")
        ApiResponse<Map<String, Map<String, String>>> resolved =
                controller.names(request(true), List.of("alice", "bob", "root", "ghost"), List.of(1L, 3L, 999L));
        assertEquals(200, resolved.getCode());
        assertEquals(Map.of("alice", "赵雷", "bob", "钱一"), resolved.getData().get("usernames"));
        assertEquals(Map.of("3", "钱一"), resolved.getData().get("ids"), "没填姓名的、不存在的都不出现");
        assertEquals(Map.of("1", "root", "3", "bob"), resolved.getData().get("idUsernames"),
                "没填姓名的也给出用户名（时间线里只记了用户 id），不存在的仍不出现");
        assertEquals(401, controller.names(request(false), List.of("alice"), null).getCode());
        assertEquals(200, controller.names(request(true), null, null).getCode(), "不带参数也安全");
    }

    @Test
    @DisplayName("用户名子串模糊匹配；完全同名优先")
    void fuzzyByUsername() {
        assertEquals(List.of("alice", "alice2"), names(search(true, "ali", null)));
        assertEquals(List.of("alice", "alice2"), names(search(true, "ALICE", null)), "大小写不敏感");
        assertEquals(List.of("alice", "alice2"), names(search(true, " alice ", null)), "两端空白忽略；完全同名仍排最前");
    }

    @Test
    @DisplayName("输入数字按精确 id 命中，也仍按用户名子串匹配")
    void numericQueryMatchesId() {
        List<Map<String, Object>> rows = search(true, "3", null);
        assertEquals(1, rows.size());
        assertEquals("bob", rows.get(0).get("username"));
        assertEquals("3", String.valueOf(rows.get(0).get("id")));
    }

    @Test
    @DisplayName("用户输入的 % _ 不当通配符用")
    void likeWildcardsAreEscaped() {
        assertEquals(List.of("under_score"), names(search(true, "under_score", null)));
        assertEquals(List.of(), names(search(true, "%", null)));
    }

    @Test
    @DisplayName("limit 生效：非法值回落默认 20，上限 50")
    void limitClamped() {
        assertEquals(1, search(true, null, 1).size());
        assertEquals(7, search(true, null, 0).size());
        assertEquals(7, search(true, null, 9999).size());
    }

    @Test
    @DisplayName("批量按 id 取用户名（空集合安全）")
    void usernamesByIds() {
        List<User> users = userRepository.findUsernamesByIds(List.of(3L, 2L, 999L));
        assertEquals(2, users.size());
        assertEquals("alice", users.get(0).username(), "按 id 升序");
        assertTrue(userRepository.findUsernamesByIds(List.of()).isEmpty());
    }

    @Test
    @DisplayName("未登录 401")
    void anonymousRejected() {
        ApiResponse<List<Map<String, Object>>> resp = controller.search(request(false), "alice", null, null);
        assertEquals(401, resp.getCode());
    }
}
