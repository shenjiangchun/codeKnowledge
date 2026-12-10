package com.huawei.hisi.agentcli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * claude CLI 适配器（v7.0 M2.7）。
 *
 * <p>真机要点（本机 claude 2.1.68 实测）：用户全局 settings.json 的 env 优先于进程 env，
 * 所以网关地址/密钥必须走每次运行的 {@code --settings <临时文件>} 注入——文件含密钥，
 * 运行结束即删。模型走 {@code ANTHROPIC_DEFAULT_MODEL}；网关侧模型代码带 provider 前缀
 * （见 {@code agentcli.claude.model-prefix}，与 ModelCapabilityResolver 的剥离逻辑对称）。
 * 提示词走 stdin（不走 argv，Windows 双引号转义是定时炸弹）。</p>
 */
@Slf4j
@Component
public class ClaudeCliAdapter implements CliAdapter {

    public static final String NAME = "claude";

    private final CommandRunner runner = CommandRunner.inheriting();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${anthropic.base-url:}")
    private String baseUrl;
    @Value("${anthropic.api-key:}")
    private String apiKey;
    @Value("${anthropic.model:}")
    private String model;
    @Value("${agentcli.claude.model-prefix:ByteDance-}")
    private String modelPrefix;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public CliDetect detect() {
        CommandRunner.CommandOutcome outcome = runner.probe(List.of("claude", "--version"), null, 10_000);
        if (outcome.exitCode() == 0) {
            return CliDetect.installed(NAME, outcome.stdout().trim());
        }
        return CliDetect.absent(NAME, "claude 未安装或不可用: " + outcome.stderr());
    }

    @Override
    public CliRunResult run(CliRunRequest request) {
        if (!detect().installed()) {
            return CliRunResult.notInstalled(NAME);
        }
        Path settingsFile = null;
        try {
            settingsFile = Files.createTempFile("claude-hisi-settings", ".json");
            Files.writeString(settingsFile, settingsJson(), StandardCharsets.UTF_8);
            List<String> command = new ArrayList<>(List.of(
                    "claude", "--settings", settingsFile.toString(),
                    "-p", "--output-format", "json"));
            List<String> events = new ArrayList<>();
            CommandRunner.CommandOutcome outcome = runner.run(command, request.workdir(), request.prompt(),
                    request.env(), request.deadlineMs(), request.cancelled(),
                    line -> {
                        if (request.eventListener() != null) {
                            request.eventListener().accept(line);
                        }
                    });
            if (outcome.timedOut()) {
                return new CliRunResult(NAME, false, -1, null,
                        "claude 运行超时（deadline " + request.deadlineMs() + "ms，已强杀）", events, outcome.durationMs());
            }
            if (outcome.exitCode() != 0) {
                return new CliRunResult(NAME, false, outcome.exitCode(), null,
                        firstLine(outcome.stderr().isBlank() ? outcome.stdout() : outcome.stderr()), events, outcome.durationMs());
            }
            JsonNode root = objectMapper.readTree(outcome.stdout());
            events.add(outcome.stdout());
            return fromResultJson(outcome.stdout(), outcome.durationMs(), events);
        } catch (IOException e) {
            return CliRunResult.failure(NAME, "claude 运行异常: " + e.getMessage(), 0);
        } finally {
            deleteQuietly(settingsFile);
        }
    }

    /** 网关模型代码带 provider 前缀（与 ModelCapabilityResolver 的剥离逻辑对称）。 */
    static String effectiveModel(String model, String prefix) {
        if (model == null || model.isBlank()) {
            return model;
        }
        if (prefix == null || prefix.isBlank() || model.startsWith(prefix)) {
            return model;
        }
        return prefix + model;
    }

    /** claude --output-format json 的结果解析（可夹具测试）。 */
    static CliRunResult fromResultJson(String stdout, long durationMs, List<String> events) {
        try {
            JsonNode root = new ObjectMapper().readTree(stdout);
            boolean isError = root.path("is_error").asBoolean(false);
            String result = root.path("result").asText("");
            if (isError || result.isBlank()) {
                return new CliRunResult(NAME, false, 0, null,
                        result.isBlank() ? "claude 无有效输出" : result, events, durationMs);
            }
            return new CliRunResult(NAME, true, 0, result, null, events, durationMs);
        } catch (IOException e) {
            return new CliRunResult(NAME, false, 0, null, "claude 输出解析失败: " + e.getMessage(), events, durationMs);
        }
    }

    /** 每次运行的 settings：网关地址 + 密钥 + 模型（模型代码带网关 provider 前缀）。 */
    private String settingsJson() throws IOException {
        Map<String, Object> env = new LinkedHashMap<>();
        if (baseUrl != null && !baseUrl.isBlank()) {
            env.put("ANTHROPIC_BASE_URL", baseUrl);
        }
        if (apiKey != null && !apiKey.isBlank()) {
            env.put("ANTHROPIC_AUTH_TOKEN", apiKey);
        }
        if (model != null && !model.isBlank()) {
            env.put("ANTHROPIC_DEFAULT_MODEL", effectiveModel(model, modelPrefix));
        }
        Map<String, Object> settings = Map.of("env", env);
        return objectMapper.writeValueAsString(settings);
    }

    private String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "未知错误";
        }
        return text.lines().findFirst().orElse("").strip();
    }

    private void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("[AgentCli] 清理 settings 临时文件失败 {}: {}", file, e.getMessage());
        }
    }
}
