package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.service.CrossServiceLinkScheduler;
import com.huawei.hisi.model.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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
    private final com.huawei.hisi.neo4j.repository.Neo4jRemoteCallRepository remoteCallRepository;

    /** 全局重算（同步执行，返回匹配结果摘要）。 */
    @PostMapping("/relink")
    public ApiResponse<Map<String, Object>> relink() {
        return ApiResponse.success(scheduler.relinkAll("manual"));
    }

    /** 按协议 × 置信度的边统计。 */
    @GetMapping("/stats")
    public ApiResponse<List<Map<String, Object>>> stats() {
        return ApiResponse.success(remoteCallRepository.stats());
    }
}
