package com.huawei.hisi.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Set;

@Slf4j
@Component
public class AdminOnlyInterceptor implements HandlerInterceptor {

    /**
     * 严格纯读的 POST 接口白名单（按读写语义而非 HTTP 方法区分权限，匿名免登录 200）：
     * 只查询/检索/纯内存计算，不写库、不写盘、不触发长任务、不发起外部探活、不消耗 LLM 生成。
     */
    static final Set<String> READ_ONLY_POST_PATHS = Set.of(
            "/api/log/query",
            "/api/vector-search/v2",
            "/api/search/semantic/v2",
            "/api/merge-analysis/diff",
            "/api/prompts/extract-variables",
            "/api/chat/_list",
            "/api/impact/analyze",
            "/api/impact/testcases",
            "/api/impact/risk",
            "/api/impact/batch",
            "/api/ops/analysis/impact",
            "/api/ops/logs/download"
    );

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        String method = request.getMethod();
        // 规则里的路径按路由解析后的口径取（去路径参数、百分号解码）：原样比对时 /api/%75sers 照样路由到 /api/users，
        // 却不命中「/api/users 的 GET 需要 ADMIN」（v6.0 真机实测）
        String uri = RoutePaths.of(request);

        // OPTIONS 预检请求放行（浏览器预检不携带 token）
        if ("OPTIONS".equals(method)) {
            return true;
        }

        // v7.0 M2.6：CodeHub webhook 入站（/api/team/webhook/**）无登录态——签名即身份，
        // 由 WebhookService 校验 HMAC-SHA256；必须在下方 401 闸之前放行
        if (uri.startsWith("/api/team/webhook")) {
            return true;
        }

        // 2026-12-08 用户拍板：接口按读写语义区分，纯读类业务接口匿名免登录（普通业务 GET 与 13 个严格纯读 POST）。
        // 团队身份读（/api/team/**）、系统配置读（/api/settings/**）、敏感管理读（/api/users/**）、
        // 带写副作用 GET（保存快照 persist!=false、/api/git/commits）与全部写操作均落到下方登录与角色闸。
        if (isAnonymousReadOnlyOperation(request, method, uri)) {
            return true;
        }

        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);

        // 需要身份上下文或写权限的接口：未登录统一返回 401
        if (ctx == null) {
            writeError(response, HttpStatus.UNAUTHORIZED, 401, "请先登录后再执行此操作");
            return false;
        }

        // 需要 ADMIN 的只读 GET（敏感管理读、带写副作用的 GET、服务配置读）：成员 403，管理员放行。
        // 必须排在下面「登录即可读」那一档之前——/api/settings/** 本来落在那一档里
        if ("GET".equals(method) && isAdminOnlyGet(request, uri)) {
            if (!ctx.isAdmin()) {
                writeError(response, HttpStatus.FORBIDDEN, 403, "仅管理员可执行此操作");
                return false;
            }
            return true;
        }

        // 依赖登录身份的团队/配置只读 GET（/api/team/**、/api/settings/**）：任意已登录成员放行，具体项目归属由控制器裁决
        if ("GET".equals(method) && isLoginRequiredReadGet(request, uri)) {
            return true;
        }

        // v6.0 team-platform：项目成员管理写操作（/api/team/projects/{id}/members）登录即可进入，
        // 由 ProjectRegistryController 按 ADMIN / 该项目 LEAD 双角色裁决
        if (uri.startsWith("/api/team/projects/") && uri.contains("/members")) {
            return true;
        }

        // P0-3（2026-12-18 体验轮复发修复）：项目设置保存（PUT /api/team/projects/{id}）登录即可进入，
        // 由 ProjectRegistryController.canManage 按 ADMIN / 该项目 LEAD 双角色裁决。
        // 上一版只给 LEAD 加了前端入口，没放行这条写接口——负责人保存代码目录被拦 403，智能体链全线阻塞
        if ("PUT".equals(method) && uri.startsWith("/api/team/projects/")
                && !uri.substring("/api/team/projects/".length()).contains("/")) {
            return true;
        }

        // v7.0 M1：成员自行申请入项目（POST /api/team/projects/{id}/apply）登录即可进入，
        // 由 ProjectRegistryController 裁决（PENDING，待负责人审批）
        if ("POST".equals(method) && uri.startsWith("/api/team/projects/") && uri.endsWith("/apply")) {
            return true;
        }

        // v7.0 M1.3：issue 写操作（/api/team/projects/{id}/issues/**）登录即可进入，
        // 由 IssueController 按成员（自己负责）/负责人/管理员裁决
        if (uri.startsWith("/api/team/projects/") && uri.contains("/issues")) {
            return true;
        }

        // v7.0 M1.6：保存视图（/api/team/views/**）写操作登录即可进入，
        // 由 SavedViewController 按 owner 隔离裁决
        if (uri.startsWith("/api/team/views")) {
            return true;
        }

        // v7.0 M1.8：收件箱（/api/team/inbox/**）写操作（已读）登录即可进入，
        // 由 InboxController 按 owner 隔离裁决
        if (uri.startsWith("/api/team/inbox")) {
            return true;
        }

        // v7.0 M2.2：agent 配置（/api/team/agents/**）写操作登录即可进入，
        // 由 AgentController 按 owner/管理员裁决
        if (uri.startsWith("/api/team/agents")) {
            return true;
        }

        // v7.0 M5.3：小队写操作（/api/team/projects/{id}/squads/**）登录即可进入，
        // 由 SquadController 按项目负责人/管理员裁决
        if (uri.startsWith("/api/team/projects/") && uri.contains("/squads")) {
            return true;
        }

        // v7.0 M5.4：协作文档写操作（/api/team/projects/{id}/docs/**）登录即可进入，
        // 由 DocController 按项目成员裁决
        if (uri.startsWith("/api/team/projects/") && uri.contains("/docs")) {
            return true;
        }

        // 2026-12-15：智能体任务的取消与重试（/api/team/tasks/{id}/cancel|retry）登录即可进入，
        // 由 TeamTaskController 按「任务绑定 issue 的项目成员 / 管理员」裁决
        if ("POST".equals(method) && uri.startsWith("/api/team/tasks/")) {
            return true;
        }

        // 2026-12-15：成员申请建团队项目（POST /api/team/projects/requests）登录即可进入，由 ProjectRegistryController 裁决；
        // 审批（/decide）不在白名单里，仍然只有管理员能做
        if ("POST".equals(method) && uri.equals("/api/team/projects/requests")) {
            return true;
        }

        // 2026-12-17 用户拍板：分析类发起/交互接口（需求分析、项目现状、Agent 会话、合入分析）
        // 管理员、项目负责人、成员都能用——登录即可进入，具体数据归属由各控制器按项目裁决
        if ("POST".equals(method)
                && (uri.startsWith("/api/ram/") || uri.startsWith("/api/merge-analysis/sessions"))) {
            return true;
        }

        // v7.0 M1：邀请制建号（POST /api/users）登录即可进入，
        // 由 UserController 按 ADMIN / 项目负责人（仅可绑定自己负责的项目）双角色裁决
        if ("/api/users".equals(uri) && "POST".equals(method)) {
            return true;
        }

        // 2026-12-15：成员改自己的姓名（PUT /api/users/me/display-name）登录即可进入，只能改自己
        if ("/api/users/me/display-name".equals(uri) && "PUT".equals(method)) {
            return true;
        }

        // 拍板（2026-12-19）：技术债发现与修复放行负责人/成员——待办同步与自动修复登录即可进入，
        // 由 WorkbenchController 按项目归属裁决（发起者写 created_by，待确认中心按归属过滤）
        if ("POST".equals(method)
                && (uri.equals("/api/workbench/items/sync")
                    || uri.equals("/api/workbench/items/autofix")
                    || (uri.startsWith("/api/workbench/items/id/") && uri.endsWith("/autofix"))
                    || (uri.startsWith("/api/workbench/runs/") && (uri.endsWith("/confirm") || uri.endsWith("/abort"))))) {
            return true;
        }

        if (!ctx.isAdmin()) {
            writeError(response, HttpStatus.FORBIDDEN, 403, "仅管理员可执行此操作");
            return false;
        }

        return true;
    }

    /**
     * 判断请求是否属于「纯读业务操作」（匿名免登录、免角色鉴权）。
     */
    static boolean isAnonymousReadOnlyOperation(HttpServletRequest request, String method, String uri) {
        if ("GET".equals(method)) {
            return !isAdminOnlyGet(request, uri) && !isLoginRequiredReadGet(request, uri);
        }
        if ("POST".equals(method)) {
            return isReadOnlyPostPath(uri);
        }
        return false;
    }

    /**
     * 虽为只读 GET 但依赖登录身份或涉及系统配置，不匿名暴露（未登录 401，已登录成员 200）。
     */
    private static boolean isLoginRequiredReadGet(HttpServletRequest request, String uri) {
        // 带写副作用的 GET：保存架构快照（persist 缺省或不为 false）。拍板（2026-12-19）是「登录即可」而不是匿名可调——
        // 放行成员时把原来 admin-only 的整条规则删掉了，这条 GET 一度落到匿名纯读里（全量回归的 2 条失败把它拦了出来，
        // 真机：匿名带 persist=true 返回 200 并落了快照）
        if (uri.equals("/api/architecture-diagnosis/report") && !"false".equalsIgnoreCase(request.getParameter("persist"))) {
            return true;
        }
        // 团队项目注册表、路径翻译层（需按调用者校验 projectId 成员归属）
        if (uri.equals("/api/team") || uri.startsWith("/api/team/")) {
            return true;
        }
        // 2026-12-22：文件改动账（含代码前后内容）——登录即可进入，由 FileChangesController 按管理员裁决
        if (uri.startsWith("/api/workbench/runs/") && uri.endsWith("/file-changes")) {
            return true;
        }
        // 系统配置与代理设置（不匿名暴露）
        return uri.equals("/api/settings") || uri.startsWith("/api/settings/");
    }

    /**
     * 需要 ADMIN 权限的 GET 接口：敏感用户管理读 + 带写副作用的 GET + 服务配置读（未登录 401，非管理员 403）。
     */
    private static boolean isAdminOnlyGet(HttpServletRequest request, String uri) {
        // 敏感管理读：用户列表/用户详情仅管理员
        if (uri.equals("/api/users") || uri.startsWith("/api/users/")) {
            return true;
        }
        // 2026-12-15：服务配置与代理设置里可能有数据库口令、API Key、代理密码——仅管理员可读（2026-12-14 真机核实：任意登录成员都能读）。
        // 代理设置单独列出来，不是 /api/settings/** 全部：以后给普通页面加的只读配置不受影响
        if (uri.equals("/api/settings/config") || uri.equals("/api/settings/proxy")) {
            return true;
        }
        // 带写副作用的 GET：执行 git.fetch() 改写本地 .git/refs/remotes
        if (uri.equals("/api/git/commits")) {
            return true;
        }
        // 2026-12-30 REL-5：可观测面（/actuator/metrics、/actuator/prometheus 等）仅管理员可读；
        // /actuator/health 保持匿名（看门狗与外部探针依赖）。
        if (uri.equals("/actuator") || uri.startsWith("/actuator/")) {
            boolean healthProbe = uri.equals("/actuator/health") || uri.startsWith("/actuator/health/");
            return !healthProbe;
        }
        // 拍板（2026-12-19）：技术债发现放行负责人/成员——架构快照持久化（persist 默认 true）不再仅管理员：
        // 登录即可调用（登录闸见 isLoginRequiredReadGet），快照归属与数据范围由控制器按项目裁决
        return false;
    }

    static boolean isReadOnlyPostPath(String uri) {
        if (READ_ONLY_POST_PATHS.contains(uri)) {
            return true;
        }
        // POST /api/prompts/{key}/render（单段 key，纯内存模板渲染）
        if (uri.startsWith("/api/prompts/") && uri.endsWith("/render")
                && uri.length() > "/api/prompts/".length() + "/render".length()) {
            String middle = uri.substring("/api/prompts/".length(), uri.length() - "/render".length());
            return !middle.isEmpty() && !middle.contains("/");
        }
        return false;
    }

    private void writeError(HttpServletResponse response, HttpStatus status, int code, String message)
            throws Exception {
        response.setStatus(status.value());
        // 先定编码再拿 Writer：只设 "application/json" 时 Tomcat 按 ISO-8859-1 写出，中文提示会变成一串 ?（v6.0 真机实测）
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(new ApiResponse<>(code, message, null)));
    }
}
