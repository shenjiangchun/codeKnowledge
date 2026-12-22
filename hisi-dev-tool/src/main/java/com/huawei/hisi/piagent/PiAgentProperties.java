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
     * SSH 工具（2026-12-22，Piora 内核借鉴 F6）：智能体操作远程主机的执行与文件工具。
     * 主机清单来自每实例的配置目录（默认 ~/.hisi-devtool/ssh.json），主机指纹 TOFU（首次信任、变化拒绝）。
     */
    private Ssh ssh = new Ssh();

    @Data
    public static class Ssh {

        /** 总开关（piagent.ssh.enabled）。 */
        private boolean enabled = true;

        /** 主机清单文件（piagent.ssh.config-file）；空 = ~/.hisi-devtool/ssh.json。 */
        private String configFile = "";

        /** 单条命令/传输时限秒（piagent.ssh.timeout-seconds）。 */
        private int timeoutSeconds = 30;
    }

    /**
     * 浏览器工具（2026-12-22，Piora 内核借鉴 P2）：agent-browser CLI（原生 Rust，零 Playwright/Puppeteer），
     * 浏览器内核走 CDP——executable-path 空着就用系统 Edge/Chrome（Windows 自带，零捆绑）。
     */
    private Browser browser = new Browser();

    @Data
    public static class Browser {

        /** 总开关（piagent.browser.enabled）。 */
        private boolean enabled = true;

        /** 浏览器可执行文件路径（piagent.browser.executable-path）；空 = 让 CLI 自己发现系统 Edge/Chrome。 */
        private String executablePath = "";
    }

    /**
     * 工具门禁（2026-12-22，Piora 内核借鉴 P1）：
     * <ul>
     *   <li>{@code audit}：所有带护栏的流都记录每次工具调用（调用阶段在 pi 侧 tool_call 钩子里先打审计行再执行）；</li>
     *   <li>{@code mode}：auto（默认，只审计不拦）/ full（同 auto）/ ask（写与执行类工具需本会话的批准，
     *       批准按「工具+参数指纹」生效）/ review（本批次行为同 ask，独立审阅模型后续再做）。</li>
     * </ul>
     */
    private ToolPermission toolPermission = new ToolPermission();

    @Data
    public static class ToolPermission {

        /** 门禁模式（piagent.tool-permission.mode）：auto | full | ask | review。 */
        private String mode = "auto";

        /** 工具调用审计开关（piagent.tool-permission.audit）。 */
        private boolean audit = true;

        /** review 模式的独立审阅模型（piagent.tool-permission.review-model-id）；空 = 用主模型。 */
        private String reviewModelId = "";

        /** 审阅调用的时限秒（piagent.tool-permission.review-timeout-seconds）。 */
        private int reviewTimeoutSeconds = 120;
    }

    /**
     * 同轮模型回退（2026-12-21，Piora 内核借鉴 P1）：一次运行以「模型服务不可用」收尾（鉴权/额度/限流/5xx/
     * 网络/停顿超时）时，按候选列表换模型重跑同一份提示词（最多 {@code max} 次，不含主模型）。
     * 候选列表为空 = 回退关闭（默认）。
     */
    private Fallback fallback = new Fallback();

    @Data
    public static class Fallback {

        /** 总开关（piagent.fallback.enabled）。 */
        private boolean enabled = true;

        /** 候选模型 ID 列表（piagent.fallback.models，逗号分隔），按顺序试；主模型（piagent.model-id）永远排最前。 */
        private java.util.List<String> models = java.util.List.of();

        /** 最多换几个候选（piagent.fallback.max）。 */
        private int max = 3;
    }

    /**
     * 模型停顿看门狗（2026-12-21，Piora 内核借鉴 P1）：pi 进程还活着、但模型侧静默挂死时，
     * 不等整轮 deadline，按「受理后首个输出的时间」与「输出之间的空闲」两档提前强杀并记为 stalled——
     * stalled 是可重试错误，调用方（模型回退链 / 合约修复循环）可以接着救。
     */
    private Stall stall = new Stall();

    @Data
    public static class Stall {

        /** 总开关（piagent.stall.enabled）。 */
        private boolean enabled = true;

        /** 首 token 档：受理 prompt 后这么久还没有任何模型侧输出（增量/整条消息/工具调用）就算停顿。 */
        private int firstTokenSeconds = 300;

        /** 空闲档：有输出之后，两次模型侧输出之间这么久没有动静就算停顿。 */
        private int idleSeconds = 180;
    }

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
