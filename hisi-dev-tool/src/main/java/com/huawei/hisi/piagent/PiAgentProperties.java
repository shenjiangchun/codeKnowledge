package com.huawei.hisi.piagent;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * pi 基建配置。两个已接线的开关：{@code piagent.flows.arch-react}（pi 是唯一实现）
 * 与 {@code piagent.flows.one-shot}（各业务流一次性结构化调用经 pi 执行的总开关，也是唯一实现）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "piagent")
public class PiAgentProperties {

    /** 总开关。关闭时安装器与运行时都不工作，所有流走老实现。 */
    private boolean enabled = true;

    /**
     * 安装目录。默认在后端项目目录内（lib/pi，gitignore），与用户主目录解耦：
     * 每台拉取分支的机器各有自己的一份，远端无需共享路径。
     * 首次启动优先从 classpath 离线包解压（内网零拉取），离线包不可用才 npm install 到这里。
     */
    private String installDir = "lib/pi";

    /** pi 包的锁定版本（离线包内容与此一致，升级 pi 时一并更换离线包并更新此值）。 */
    private String packageVersion = "1.10.0";

    /** npm 源（离线包不可用时的兜底安装通道）。 */
    private String registry = "https://registry.npmmirror.com";

    /** 是否用 classpath 里的离线包安装 pi（piagent.offline-enabled）。关掉后每次全新安装都走 npm。 */
    private boolean offlineEnabled = true;

    /** 配置目录（models.json / mcp.json / settings.json / skills），默认同样在项目内（lib/pi-agent）。 */
    private String agentDir = "lib/pi-agent";

    /**
     * 模型网关（Anthropic 协议）与模型 ID：只在 application.yml 定义（piagent.model-base-url / piagent.model-id），
     * 这里不给默认值——一个值两处默认属于重复，改一处忘一处就是事故（远端要按自己的网关覆盖这两个键）。
     */
    private String modelBaseUrl;
    private String modelId;

    /** 同时运行的 pi 进程上限。每个流的每次模型调用都是一个进程，几个流并行时都要占槽位。 */
    private int maxConcurrentProcesses = 4;

    /** 单次流的 deadline（分钟），超时 abort 并强杀进程。 */
    private int deadlineMinutes = 60;

    /**
     * 一次性结构化调用（one-shot）的思考档位：{@code off}（默认，最快；本地模型接受）或 {@code low}。
     *
     * <p>远端网关的模型「始终思考」时，{@code off} 必被拒（400/1210，只接受 low/high/max 档）。
     * 远端在 {@code application-local.yml} 里配 {@code piagent.one-shot-thinking-level: low} 即可
     * 从第一次调用起就不撞 1210（不配时仍有运行时自愈：首次被拒后进程内记住、改用 low，
     * 但每次重启后的第一次调用会多一条 WARN）。
     *
     * <p><b>键名是连字符形式</b>（{@code one-shot-thinking-level}，对应字段 {@code oneShotThinkingLevel} 的
     * relaxed binding）。点分形式 {@code piagent.one-shot.thinking-level} 会被 Spring 当「不存在字段」静默忽略
     * （ignoreUnknownFields 默认开，不报错也不生效）——真机按错误键配置后仍然每次重启撞一次 1210。
     * 绑定回归用例见 {@code PiAgentPropertiesBindingTest}。
     */
    private String oneShotThinkingLevel = "off";

    /** 每流开关：arch-react 已是 pi 唯一实现（手动循环已删除）；one-shot 是各业务流结构化调用经 pi 的总开关。 */
    private Map<String, Boolean> flows = Map.of(
            "arch-react", true,
            "one-shot", true);

    /** 通用上下文管理：所有流提交给 pi 的提示词在发出前都先做预算检查与保形压缩（见 {@link com.huawei.hisi.piagent.context.PromptBudget}）。 */
    private Context context = new Context();

    @Data
    public static class Context {

        /**
         * 单次提交（system + user）允许占用的 token 上限，超出就压缩。
         * 给工具定义、工具结果和最终回答留出窗口；pi 自带的会话压缩管的是运行中越长越大的那部分。
         */
        private int maxInputTokens = 32000;

        /** pi 会话压缩的触发保留量：上下文超过「窗口 − 保留量」时总结较早轮次。pi 按 4 字符/token 估算，对中文偏乐观，所以调大。 */
        private int compactionReserveTokens = 32000;

        /** pi 会话压缩时保留的最近内容（token）。 */
        private int compactionKeepRecentTokens = 20000;
    }

    public boolean flowEnabled(String flow) {
        return enabled && Boolean.TRUE.equals(flows.getOrDefault(flow, false));
    }
}
