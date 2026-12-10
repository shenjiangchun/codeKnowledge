package com.huawei.hisi.agentcli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * codex CLI 适配器（v7.0 M2.7）：{@code codex exec --json}。
 * 本机未安装 → 探测 absent，真机联调挂起（需 OpenAI 凭据与 codex 安装）。
 */
@Slf4j
@Component
public class CodexCliAdapter implements CliAdapter {

    public static final String NAME = "codex";

    private final CommandRunner runner;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CodexCliAdapter() {
        this(CommandRunner.inheriting());
    }

    public CodexCliAdapter(CommandRunner runner) {
        this.runner = runner;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public CliDetect detect() {
        CommandRunner.CommandOutcome outcome = runner.probe(List.of("codex", "--version"), null, 10_000);
        if (outcome.exitCode() == 0) {
            return CliDetect.installed(NAME, outcome.stdout().trim());
        }
        return CliDetect.absent(NAME, "codex 未安装（真机联调挂起）");
    }

    @Override
    public CliRunResult run(CliRunRequest request) {
        if (!detect().installed()) {
            return CliRunResult.notInstalled(NAME);
        }
        List<String> command = new ArrayList<>(List.of("codex", "exec", "--json"));
        if (request.workdir() != null) {
            command.add("--cd");
            command.add(request.workdir().toString());
        }
        List<String> events = new ArrayList<>();
        CommandRunner.CommandOutcome outcome = runner.run(command, request.workdir(), request.prompt(),
                request.env(), request.deadlineMs(), request.cancelled(),
                line -> {
                    events.add(line);
                    if (request.eventListener() != null) {
                        request.eventListener().accept(line);
                    }
                });
        if (outcome.timedOut()) {
            return new CliRunResult(NAME, false, -1, null, "codex 运行超时（已强杀）", events, outcome.durationMs());
        }
        if (outcome.exitCode() != 0) {
            return new CliRunResult(NAME, false, outcome.exitCode(), null,
                    outcome.stderr().isBlank() ? "退出码 " + outcome.exitCode() : outcome.stderr(), events, outcome.durationMs());
        }
        try {
            JsonNode root = objectMapper.readTree(outcome.stdout());
            return new CliRunResult(NAME, true, outcome.exitCode(),
                    root.path("output").asText(""), null, events, outcome.durationMs());
        } catch (IOException e) {
            return new CliRunResult(NAME, false, outcome.exitCode(), null,
                    "codex 输出解析失败: " + e.getMessage(), events, outcome.durationMs());
        }
    }
}
