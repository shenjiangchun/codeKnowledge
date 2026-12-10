package com.huawei.hisi.agentcli;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.Map;

/**
 * CLI 适配器管理面（v7.0 M2.7）：
 * - GET /api/team/agents/cli —— 六 CLI 探测（登录可见）
 * - POST /api/team/agents/cli/run —— 真机跑一次任务（仅管理员，消耗 LLM 配额）
 */
@RestController
@RequestMapping("/api/team/agents/cli")
@RequiredArgsConstructor
public class AgentCliController {

    private final CliAdapterRegistry registry;

    @GetMapping
    public ApiResponse<Map<String, CliDetect>> detectAll() {
        return ApiResponse.success(registry.detectAll());
    }

    @PostMapping("/run")
    public ApiResponse<CliRunResult> run(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<CliRunResult>builder().code(403).message("仅管理员可触发 CLI 运行").build();
        }
        String cli = body.get("cli") == null ? null : String.valueOf(body.get("cli"));
        CliAdapter adapter = registry.adapter(cli).orElse(null);
        if (adapter == null) {
            return ApiResponse.<CliRunResult>builder().code(400).message("未知 CLI：" + cli).build();
        }
        String prompt = body.get("prompt") == null ? "" : String.valueOf(body.get("prompt"));
        long deadlineMs = body.get("deadlineMs") instanceof Number n
                ? Math.min(n.longValue(), CliRunRequest.DEFAULT_DEADLINE_MS * 3) : CliRunRequest.DEFAULT_DEADLINE_MS;
        Path workdir = body.get("workdir") == null ? null : Path.of(String.valueOf(body.get("workdir")));
        CliRunResult result = adapter.run(CliRunRequest.of(prompt, workdir, deadlineMs));
        if (result.ok()) {
            return ApiResponse.success(result);
        }
        return ApiResponse.<CliRunResult>builder().code(500).message(result.error()).data(result).build();
    }
}
