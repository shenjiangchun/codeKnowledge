package com.huawei.hisi.agentcli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * dsh CLI 适配器（v7.0 M2.7）：上游 deepseek-ai/dsh 的 stdio JSONL 协议。
 * 本机 npx 无此包 → 探测 absent，真机联调挂起（先验证上游可获得性，再回填协议细节）。
 */
@Slf4j
@Component
public class DshCliAdapter implements CliAdapter {

    public static final String NAME = "dsh";

    private final CommandRunner runner;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public DshCliAdapter() {
        this(CommandRunner.inheriting());
    }

    public DshCliAdapter(CommandRunner runner) {
        this.runner = runner;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public CliDetect detect() {
        CommandRunner.CommandOutcome outcome = runner.probe(List.of("dsh", "--version"), null, 10_000);
        if (outcome.exitCode() == 0) {
            return CliDetect.installed(NAME, outcome.stdout().trim());
        }
        return CliDetect.absent(NAME, "dsh 未安装（npx 无此包，上游可获得性待验证）");
    }

    @Override
    public CliRunResult run(CliRunRequest request) {
        if (!detect().installed()) {
            return CliRunResult.notInstalled(NAME);
        }
        // stdio JSONL：请求行 {"prompt": "..."}，响应按行 JSON 事件，最后一行含 done
        List<String> events = new ArrayList<>();
        CommandRunner.CommandOutcome outcome = runner.run(List.of("dsh"), request.workdir(),
                "{\"prompt\":" + objectMapper.valueToTree(request.prompt()).toString() + "}\n",
                request.env(), request.deadlineMs(), request.cancelled(),
                line -> {
                    events.add(line);
                    if (request.eventListener() != null) {
                        request.eventListener().accept(line);
                    }
                });
        if (outcome.timedOut()) {
            return new CliRunResult(NAME, false, -1, null, "dsh 运行超时（已强杀）", events, outcome.durationMs());
        }
        if (outcome.exitCode() != 0) {
            return new CliRunResult(NAME, false, outcome.exitCode(), null,
                    outcome.stderr().isBlank() ? "退出码 " + outcome.exitCode() : outcome.stderr(), events, outcome.durationMs());
        }
        StringBuilder text = new StringBuilder();
        for (String line : events) {
            if (line == null || line.isBlank()) {
                continue;
            }
            try {
                JsonNode node = objectMapper.readTree(line);
                if (node.hasNonNull("text")) {
                    text.append(node.path("text").asText());
                }
            } catch (IOException e) {
                log.debug("[AgentCli] dsh 事件行解析失败");
            }
        }
        if (text.isEmpty()) {
            return new CliRunResult(NAME, false, outcome.exitCode(), null, "dsh 无有效输出", events, outcome.durationMs());
        }
        return new CliRunResult(NAME, true, outcome.exitCode(), text.toString(), null, events, outcome.durationMs());
    }
}
