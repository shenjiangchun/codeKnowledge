package com.huawei.hisi.piagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * 独立审阅模型（2026-12-22，Piora 内核借鉴 D4）：工具门禁 review 模式下，被拦的写/执行类工具调用
 * 不再直接等人工，而是先让一次一次性结构化调用独立判断允许/拒绝。判「允许」→ 按（工具, 指纹）自动批准，
 * 下一次同参数调用直接放行；判「拒绝」或审阅调用本身失败 → 落人工审批队列（宁缺毋滥，不给模型放权）。
 *
 * <p>审阅用 ONE_SHOT 清单（无工具、不思考），与业务流完全隔离——被审的调用已经拦下来了，审阅结论只影响
 * 「下一次同样调用」要不要放行；当前这一次被拦的事实不改变。
 */
@Slf4j
@Component
public class ToolReviewer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SYSTEM_PROMPT = """
            你是工具调用安全审阅员。给你一次被拦截的智能体工具调用（工具名 + 参数摘要），判断这次调用
            是否是常规开发操作。常规开发操作包括：写项目文件、运行构建与测试（mvn/npm/pytest 等）、
            git 操作、安装项目依赖、启动项目本地服务。以下情况必须拒绝：破坏性命令（删库、格式化、递归强删）、
            读写工作区之外的文件、访问凭据/密钥、下载并执行外部程序、提权、关停系统、大规模外发数据。
            只输出一个 JSON 对象：{"decision": "approve" 或 "deny", "reason": "一句话理由"}。
            判断不了按 deny。""";

    private final PiFlowClient piClient;
    private final PiAgentInstaller installer;
    private final PiAgentProperties properties;

    public ToolReviewer(PiFlowClient piClient, PiAgentInstaller installer, PiAgentProperties properties) {
        this.piClient = piClient;
        this.installer = installer;
        this.properties = properties;
    }

    /** 审阅一次被拦的调用：approve / deny / null（审阅失败=按 deny 处理，走人工）。 */
    public String review(String sessionId, String tool, String argsPreview) {
        PiAgentProperties.ToolPermission tp = properties.getToolPermission();
        String modelId = tp == null ? null : tp.getReviewModelId();
        long timeoutSeconds = tp == null ? 120 : Math.max(30, tp.getReviewTimeoutSeconds());
        String prompt = "被拦的工具调用：\n工具：" + tool + "\n参数（前 500 字符）：\n"
                + (argsPreview == null ? "" : argsPreview.substring(0, Math.min(argsPreview.length(), 500)));
        long deadlineAt = System.currentTimeMillis() + timeoutSeconds * 1000L;
        try {
            PiFlowClient.PiResult result = modelId == null || modelId.isBlank()
                    ? piClient.run(FlowToolManifest.ONE_SHOT, "review-" + shortId(), workdir(), null,
                            SYSTEM_PROMPT, prompt, null, () -> System.currentTimeMillis() > deadlineAt)
                    : piClient.runWithModel(FlowToolManifest.ONE_SHOT, "review-" + shortId(), workdir(), null,
                            SYSTEM_PROMPT, prompt, null, () -> System.currentTimeMillis() > deadlineAt, modelId);
            String text = result.finalText();
            if (text == null || text.isBlank()) {
                log.warn("[ToolReview] 审阅没有产出（{}），按 deny 走人工", result.note());
                return null;
            }
            Map<String, Object> json = PiAgentLlmClient.firstObject(text);
            if (json == null || json.isEmpty()) {
                log.warn("[ToolReview] 审阅输出不是 JSON（{} 字符），按 deny 走人工", text.length());
                return null;
            }
            String decision = String.valueOf(json.getOrDefault("decision", ""));
            if (!"approve".equalsIgnoreCase(decision)) {
                log.info("[ToolReview] 拒绝 {}：{}", tool, json.getOrDefault("reason", ""));
                return "deny";
            }
            log.info("[ToolReview] 允许 {}（{}）", tool, json.getOrDefault("reason", ""));
            return "approve";
        } catch (Exception e) {
            log.warn("[ToolReview] 审阅调用失败（按 deny 走人工）: {}", e.getMessage());
            return null;
        }
    }

    private Path workdir() {
        try {
            Path dir = installer.agentDir().resolve("scratch");
            java.nio.file.Files.createDirectories(dir);
            return dir;
        } catch (Exception e) {
            return installer.agentDir();
        }
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
