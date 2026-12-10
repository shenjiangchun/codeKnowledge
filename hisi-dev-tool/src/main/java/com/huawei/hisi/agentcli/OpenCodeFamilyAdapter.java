package com.huawei.hisi.agentcli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * OpenCode 家族适配器（v7.0 M2.7）：opencode / codearts / deveco 共用事件协议后端。
 *
 * <p>三者都讲 {@code run --format json} 的 NDJSON 事件流（design 2.4）。参数差异表：</p>
 * <ul>
 *   <li>opencode：{@code --prompt} + {@code --dir} 都支持</li>
 *   <li>codearts：无 {@code --dir}（工作目录由调用进程 cwd 决定）</li>
 *   <li>deveco：无 {@code --prompt}（系统上下文走 AGENTS.md 文件），暂无 MCP 注入</li>
 * </ul>
 * <p>本机均未安装 → 探测为 absent；适配器逻辑经夹具测试，真机联调挂起待内网资源。</p>
 */
@Slf4j
public class OpenCodeFamilyAdapter implements CliAdapter {

    public static final String OPENCODE = "opencode";
    public static final String CODEARTS = "codearts";
    public static final String DEVECO = "deveco";

    private final String cliName;
    private final CommandRunner runner;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OpenCodeFamilyAdapter() {
        this(OPENCODE, CommandRunner.inheriting());
    }

    public OpenCodeFamilyAdapter(String cliName, CommandRunner runner) {
        this.cliName = cliName;
        this.runner = runner;
    }

    @Override
    public String name() {
        return cliName;
    }

    @Override
    public CliDetect detect() {
        CommandRunner.CommandOutcome outcome = runner.probe(List.of(cliName, "--version"), null, 10_000);
        if (outcome.exitCode() == 0) {
            return CliDetect.installed(cliName, outcome.stdout().trim());
        }
        return CliDetect.absent(cliName, cliName + " 未安装（真机联调挂起待内网资源）");
    }

    @Override
    public CliRunResult run(CliRunRequest request) {
        if (!detect().installed()) {
            return CliRunResult.notInstalled(cliName);
        }
        List<String> command = commandArgs(request);
        Path agentsFile = null;
        if (DEVECO.equals(cliName)) {
            try {
                agentsFile = Files.createTempFile("deveco-agents", ".md");
                Files.writeString(agentsFile, request.prompt() == null ? "" : request.prompt(),
                        StandardCharsets.UTF_8);
                command.add("--agents-file");
                command.add(agentsFile.toString());
            } catch (IOException e) {
                return CliRunResult.failure(cliName, "deveco AGENTS.md 写入失败: " + e.getMessage(), 0);
            }
        }
        List<String> events = new ArrayList<>();
        try {
            CommandRunner.CommandOutcome outcome = runner.run(command, request.workdir(), null,
                    request.env(), request.deadlineMs(), request.cancelled(),
                    line -> {
                        events.add(line);
                        if (request.eventListener() != null) {
                            request.eventListener().accept(line);
                        }
                    });
            if (outcome.timedOut()) {
                return new CliRunResult(cliName, false, -1, null, cliName + " 运行超时（已强杀）", events, outcome.durationMs());
            }
            if (outcome.exitCode() != 0) {
                return new CliRunResult(cliName, false, outcome.exitCode(), null,
                        outcome.stderr().isBlank() ? "退出码 " + outcome.exitCode() : outcome.stderr(), events, outcome.durationMs());
            }
            return parseEvents(events, outcome.durationMs());
        } finally {
            if (agentsFile != null) {
                try {
                    Files.deleteIfExists(agentsFile);
                } catch (IOException ignored) {
                    // 清理失败不影响结果
                }
            }
        }
    }

    /** 参数差异表：codearts 无 --dir；deveco 无 --prompt（AGENTS.md 由 run 补齐）。 */
    List<String> commandArgs(CliRunRequest request) {
        List<String> command = new ArrayList<>(List.of(cliName, "run", "--format", "json"));
        if (!DEVECO.equals(cliName)) {
            command.add("--prompt");
            command.add(request.prompt());
        }
        if (!CODEARTS.equals(cliName) && request.workdir() != null) {
            command.add("--dir");
            command.add(request.workdir().toString());
        }
        return command;
    }

    /** NDJSON 事件流解析：run_result 是权威最终文本（覆盖增量 text_delta）；没有则拼接 delta。 */
    CliRunResult parseEvents(List<String> events, long durationMs) {
        StringBuilder text = new StringBuilder();
        StringBuilder resultText = new StringBuilder();
        String error = null;
        boolean seenResult = false;
        for (String line : events) {
            if (line == null || line.isBlank()) {
                continue;
            }
            try {
                JsonNode node = objectMapper.readTree(line);
                String type = node.path("type").asText("");
                switch (type) {
                    case "run_result" -> {
                        seenResult = true;
                        JsonNode result = node.path("result");
                        if (result.isTextual()) {
                            resultText.append(result.asText());
                        } else {
                            resultText.append(result.toString());
                        }
                    }
                    case "run_error" -> {
                        error = node.path("error").asText("run_error");
                        seenResult = true;
                    }
                    case "text_delta" -> text.append(node.path("text").asText(""));
                    default -> { /* run_start / tool_use 等元数据事件忽略 */ }
                }
            } catch (Exception e) {
                log.debug("[AgentCli] 事件行解析失败: {}", line.substring(0, Math.min(80, line.length())));
            }
        }
        if (error != null) {
            return new CliRunResult(cliName, false, -1, null, error, events, durationMs);
        }
        String output = seenResult ? resultText.toString() : text.toString();
        if (output.isEmpty()) {
            return new CliRunResult(cliName, false, -1, null, cliName + " 无有效结果事件", events, durationMs);
        }
        return new CliRunResult(cliName, true, 0, output, null, events, durationMs);
    }
}
