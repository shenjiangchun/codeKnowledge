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
 * <p>权限口径：任意已登录成员可查，只出 id / 用户名 / 角色 / 状态四列（不含口令、创建时间等管理信息），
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

    /** q 匹配用户名子串或精确 id；为空按用户名取前 limit 条（下拉打开即有内容）。 */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> search(HttpServletRequest request,
                                                          @RequestParam(required = false) String q,
                                                          @RequestParam(required = false) Integer limit) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        int size = limit == null || limit < 1 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (User u : userRepository.searchDirectory(q, size)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", u.id());
            row.put("username", u.username());
            row.put("role", u.role());
            row.put("status", u.status());
            rows.add(row);
        }
        return ApiResponse.success(rows);
    }
}
