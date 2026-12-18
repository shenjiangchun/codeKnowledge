package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader;
import com.huawei.hisi.knowledgegraph.service.FrontendBackendLinkScheduler;
import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.model.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 前端 → 后端 跨层弱依赖边：手动重算与查看。日常不需要人工触发——0 点全局重算、建图后自动局部重连；
 * 前端项目直接走 KG 建图队列（不再有「绑定」概念）。
 */
@RestController
@RequestMapping("/api/knowledge-graph/frontend-backend")
@RequiredArgsConstructor
public class FrontendBackendLinkController {

    private final FrontendBackendLinkScheduler scheduler;
    private final FrontendBackendFactReader factReader;

    @Value("${xservice.link.enabled:true}")
    private boolean linkEnabled;

    /**
     * 重算（同步执行，返回匹配结果摘要）。
     * 传 projectPaths = 聚合项目范围（前端调用方与后端入口都限定在范围内，范围外目标落 UNRESOLVED）；
     * 不传 = 全局（旧行为，0 点 cron 同口径）。
     * 2026-12-17：手动入口补开关检查——此前绕过了 {@code xservice.link.enabled}（开关只拦 0 点定时任务），
     * 在「已关闭重算」的环境里点按钮照样往图库写边。
     */
    @PostMapping("/relink")
    public ApiResponse<Map<String, Object>> relink(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        if (!linkEnabled) {
            return ApiResponse.<Map<String, Object>>builder().code(409)
                    .message("跨层重算已关闭（xservice.link.enabled=false）：0 点定时任务不会执行，手动触发同样被禁止；打开开关后重试")
                    .build();
        }
        List<String> scope = ProjectPathResolver.resolve(projectPath, projectPaths);
        return ApiResponse.success(scheduler.relinkAll("manual", scope));
    }

    /** 边统计：置信度分布。 */
    @GetMapping("/stats")
    public ApiResponse<List<Map<String, Object>>> stats() {
        return ApiResponse.success(factReader.callBackendStats());
    }

    /** 边明细（带两端信息与置信度）；不传 projectPaths = 全部。 */
    @GetMapping("/edges")
    public ApiResponse<List<Map<String, Object>>> edges(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        return ApiResponse.success(factReader.callBackendEdges(paths));
    }
}
