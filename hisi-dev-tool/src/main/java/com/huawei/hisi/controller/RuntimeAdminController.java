package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.runtime.ChainExecutor;
import com.huawei.hisi.runtime.HiSiPlatformWorker;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 运行时管理（v7.0 M2.3）：列表（管理员全部 / 本人自己的 + 平台内置）、令牌轮换（30 天）与吊销。
 * 写操作走 ADMIN 闸（拦截器默认）；列表登录可读后按身份过滤。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/runtimes")
@RequiredArgsConstructor
public class RuntimeAdminController {

    private final RuntimeRepository runtimeRepository;
    private final RuntimeProtocolService protocolService;
    private final ChainExecutor chainExecutor;

    /** 注册指引里对外显示的平台地址（成员机启动器的 --server）；留空则按本次请求的对外地址推断。 */
    @Value("${hisi-runtime.public-url:}")
    private String publicUrl = "";

    /** 列表：管理员全部；成员看自己名下的，外加平台内置运行时（智能体的执行位置留空就是它）。 */
    @GetMapping
    public ApiResponse<List<RuntimeRepository.RuntimeRow>> list(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<List<RuntimeRepository.RuntimeRow>>builder().code(401).message("请先登录").build();
        }
        List<RuntimeRepository.RuntimeRow> all = runtimeRepository.findAllRuntimes();
        if (ctx.isAdmin()) {
            return ApiResponse.success(all);
        }
        return ApiResponse.success(all.stream()
                .filter(r -> ctx.username().equals(r.owner()) || HiSiPlatformWorker.PLATFORM_RUNTIME_NAME.equals(r.name()))
                .toList());
    }

    /**
     * 平台内置运行时的能力声明：能不能交付代码、需要项目登记什么。界面上据此说明智能体的「执行位置」，
     * 不把改不了代码的执行器显示成能交付代码。
     */
    @GetMapping("/platform-capabilities")
    public ApiResponse<Map<String, Object>> platformCapabilities(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        boolean simulated = chainExecutor.simulated();
        boolean tooled = chainExecutor.canModifyCode();
        return ApiResponse.success(Map.of(
                "name", HiSiPlatformWorker.PLATFORM_RUNTIME_NAME,
                "executor", chainExecutor.name(),
                "canDeliverCode", tooled || simulated,
                "needsProjectCodeDir", tooled && !simulated,
                "simulated", simulated,
                "capability", chainExecutor.capability()));
    }

    /**
     * 成员机运行时注册指引里要显示的平台地址（成员电脑上的启动器必须直连后端 /api/v1/runtime/**，
     * 不能拿浏览器里前端开发服务器的 origin，例如 localhost:5173 在成员电脑上指向成员自己的电脑）。
     * 优先配置 {@code hisi-runtime.public-url}（环境变量 HISI_RUNTIME_PUBLIC_URL）；否则用本次请求的对外地址
     * （反代透传的 X-Forwarded-Proto / X-Forwarded-Host 优先，其次 Host 头）。localhost 标记给界面出提示。
     */
    @GetMapping("/registration-info")
    public ApiResponse<Map<String, Object>> registrationInfo(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        String configured = publicUrl == null ? "" : publicUrl.trim();
        boolean fromConfig = !configured.isEmpty();
        String serverUrl = fromConfig ? stripTrailingSlash(configured) : requestBaseUrl(request);
        return ApiResponse.success(Map.of(
                "serverUrl", serverUrl,
                "source", fromConfig ? "configured" : "request",
                "localhost", isLoopbackHost(hostOf(serverUrl))));
    }

    /** 本次请求的对外根地址：X-Forwarded-* 优先（多层代理取第一个值），其次 Host 头，最后退回 servlet 的 serverName/port。 */
    static String requestBaseUrl(HttpServletRequest request) {
        String proto = headerToken(request.getHeader("X-Forwarded-Proto"));
        if (proto == null || !proto.matches("(?i)https?")) {
            proto = request.getScheme();
        }
        String host = headerToken(request.getHeader("X-Forwarded-Host"));
        if (!isValidHost(host)) {
            host = headerToken(request.getHeader("Host"));
        }
        if (!isValidHost(host)) {
            int port = request.getServerPort();
            boolean defaultPort = ("http".equalsIgnoreCase(proto) && port == 80)
                    || ("https".equalsIgnoreCase(proto) && port == 443);
            host = request.getServerName() + (port <= 0 || defaultPort ? "" : ":" + port);
        }
        String context = request.getContextPath();
        return proto + "://" + host + (context == null || "/".equals(context) ? "" : context);
    }

    /** 逗号分隔的转发头（多层代理）取第一个非空值。 */
    private static String headerToken(String header) {
        if (header == null) {
            return null;
        }
        for (String part : header.split(",")) {
            String token = part.trim();
            if (!token.isEmpty()) {
                return token;
            }
        }
        return null;
    }

    private static boolean isValidHost(String host) {
        return host != null && host.matches("[A-Za-z0-9.\\-:\\[\\]]+");
    }

    private static String stripTrailingSlash(String value) {
        String out = value;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    static String hostOf(String url) {
        try {
            String host = java.net.URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase().replace("[", "").replace("]", "");
        return h.equals("localhost") || h.equals("::1") || h.equals("0.0.0.0")
                || h.startsWith("127.") || h.endsWith(".localhost");
    }

    /** 轮换长期令牌：旧令牌立即失效，返回新令牌（仅此一次可见）。 */
    @PostMapping("/{id}/rotate")
    public ApiResponse<Map<String, Object>> rotate(@PathVariable Long id) {
        if (runtimeRepository.findRuntimeById(id).isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("运行时不存在").build();
        }
        String newToken = protocolService.rotateRuntimeToken(id);
        return ApiResponse.success(Map.of("runtimeToken", newToken,
                "ttlMs", RuntimeProtocolService.RUNTIME_TOKEN_TTL_MS));
    }

    /** 吊销：清令牌，全部请求 401，需管理员重新签发（rotate）。 */
    @PostMapping("/{id}/revoke")
    public ApiResponse<Void> revoke(@PathVariable Long id) {
        if (runtimeRepository.findRuntimeById(id).isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("运行时不存在").build();
        }
        protocolService.revokeRuntimeToken(id);
        return ApiResponse.success(null);
    }
}
