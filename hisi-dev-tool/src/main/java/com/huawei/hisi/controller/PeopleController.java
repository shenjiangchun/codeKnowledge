package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队通讯录（v7.0 体验补全）：成员/负责人选择器的模糊搜索数据源。
 *
 * <p>权限口径：任意已登录成员可查，只出 id / 用户名 / 姓名 / 角色 / 状态五列（不含口令、创建时间等管理信息），
 * 且不含禁用账号——与 /api/users（敏感管理读，仅管理员）分开。理由：项目负责人（非管理员）要给项目/小队加成员、
 * 给 issue 指派，必须能按名字找到人；用户名本身已通过项目成员列表、issue 创建人、评论作者对成员可见。</p>
 */
@RestController
@RequestMapping("/api/team/people")
@RequiredArgsConstructor
public class PeopleController {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;

    private final UserRepository userRepository;

    /** q 匹配用户名子串、姓名子串或精确 id；为空按用户名取前 limit 条（下拉打开即有内容）。
     *  带 projectId = 只列该项目成员（P1-10：指派下拉不再混进全平台账号）。 */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> search(HttpServletRequest request,
                                                          @RequestParam(required = false) String q,
                                                          @RequestParam(required = false) Integer limit,
                                                          @RequestParam(required = false) String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        int size = limit == null || limit < 1 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        List<User> users = (projectId != null && !projectId.isBlank())
                ? userRepository.searchMembersOfProject(projectId, q, size)
                : userRepository.searchDirectory(q, size);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (User u : users) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", u.id());
            row.put("username", u.username());
            row.put("displayName", u.displayName() == null ? "" : u.displayName());
            row.put("role", u.role());
            row.put("status", u.status());
            rows.add(row);
        }
        return ApiResponse.success(rows);
    }

    /**
     * 批量把用户名 / 用户 id 换成姓名（2026-12-15：issue 列表的负责人、评论作者、时间线不再只显示一串账号名）。
     * 页面拿到一批用户名和 id 后一次问齐；没填姓名的人不出现在结果里，页面退回显示用户名。
     * 参数可重复：{@code ?username=alice&username=bob&id=3&id=4}。
     * {@code ids} 是 id → 姓名；{@code idUsernames} 是 id → 用户名（时间线里的指派事件只记了 id，
     * 人没填姓名时页面用它在两者之间退回，不用再拉通讯录对）。
     */
    @GetMapping("/names")
    public ApiResponse<Map<String, Map<String, String>>> names(HttpServletRequest request,
                                                               @RequestParam(required = false) List<String> username,
                                                               @RequestParam(required = false) List<Long> id) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Map<String, String>>>builder().code(401).message("请先登录").build();
        }
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        out.put("usernames", userRepository.displayNamesByUsernames(username));
        out.put("ids", userRepository.displayNamesByIds(id));
        out.put("idUsernames", userRepository.usernamesByIds(id));
        return ApiResponse.success(out);
    }
}
