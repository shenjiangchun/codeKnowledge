package com.huawei.hisi.agentcli;

import com.huawei.hisi.piagent.FlowToolManifest;
import com.huawei.hisi.piagent.PiFlowClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * pi 适配器（v7.0 M2.7）：复用 {@link PiFlowClient}，走 one-shot 清单（无工具、无 MCP、关思考）。
 * pi 是 jar 内置引擎（启动自检/自愈安装），不依赖外部 CLI 安装；真机已在既有修复/分析流验证。
 */
@Slf4j
@Component
public class PiCliAdapter implements CliAdapter {

    public static final String NAME = "pi";

    private final PiFlowClient piFlowClient;

    public PiCliAdapter(PiFlowClient piFlowClient) {
        this.piFlowClient = piFlowClient;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public CliDetect detect() {
        return CliDetect.installed(NAME, "jar 内置（PiFlowClient 自检安装）");
    }

    @Override
    public CliRunResult run(CliRunRequest request) {
        String sessionId = "cli-" + UUID.randomUUID();
        Path workdir = request.workdir();
        if (workdir == null) {
            try {
                workdir = java.nio.file.Files.createTempDirectory("pi-cli");
            } catch (Exception e) {
                return CliRunResult.failure(NAME, "临时工作目录创建失败: " + e.getMessage(), 0);
            }
        }
        List<Map<String, Object>> toolCalls = new java.util.ArrayList<>();
        PiFlowClient.PiResult result = piFlowClient.run(FlowToolManifest.ONE_SHOT, sessionId, workdir,
                List.of(), null, request.prompt(), event -> {
                    if (request.eventListener() != null) {
                        try {
                            request.eventListener().accept(new com.fasterxml.jackson.databind.ObjectMapper()
                                    .writeValueAsString(event));
                        } catch (Exception ignored) {
                            // 事件转发失败不影响主流程
                        }
                    }
                    if ("tool_call".equals(event.get("type"))) {
                        toolCalls.add(event);
                    }
                }, request.cancelled());
        if (result.timedOut()) {
            return new CliRunResult(NAME, false, -1, null, "pi 运行超时（deadline 到，进程已回收）", List.of(), 0);
        }
        if (result.finalText() == null || result.finalText().isBlank()) {
            return new CliRunResult(NAME, false, -1, null,
                    result.note() == null ? "pi 无有效输出" : result.note(), List.of(), 0);
        }
        return new CliRunResult(NAME, true, 0, result.finalText(), result.note(), List.of(), 0);
    }
}
