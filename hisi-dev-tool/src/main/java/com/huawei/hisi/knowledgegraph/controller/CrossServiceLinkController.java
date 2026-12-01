package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.service.CrossServiceLinkScheduler;
import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.model.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 跨服务弱依赖边：手动重算与查看。日常不需要人工触发——每天 0 点自动全局重算，
 * 项目建图/刷新后自动局部重连；这里的接口供「刚接入一批项目想立刻看结果」和排障使用。
 */
@RestController
@RequestMapping("/api/knowledge-graph/cross-service")
@RequiredArgsConstructor
public class CrossServiceLinkController {

    private final CrossServiceLinkScheduler scheduler;
    private final com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader factReader;

    /**
     * 重算（同步执行，返回匹配结果摘要）。
     * 传 projectPaths = 聚合项目范围（调用方与提供方都限定在范围内，范围外目标落 UNRESOLVED）；
     * 不传 = 全局（旧行为，0 点 cron 同口径）。
     */
    @PostMapping("/relink")
    public ApiResponse<Map<String, Object>> relink(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> scope = ProjectPathResolver.resolve(projectPath, projectPaths);
        return ApiResponse.success(scheduler.relinkAll("manual", scope));
    }

    /** 按协议 × 置信度的边统计。 */
    @GetMapping("/stats")
    public ApiResponse<List<Map<String, Object>>> stats() {
        return ApiResponse.success(factReader.remoteCallStats());
    }

    /**
     * 跨服务边明细（带两端方法、协议、置信度、匹配证据），给「跨服务调用」页签用。
     * 不传 projectPath(s) = 全部。
     */
    @GetMapping("/edges")
    public ApiResponse<List<Map<String, Object>>> edges(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        return ApiResponse.success(factReader.remoteEdgeList(paths));
    }
}
