package com.huawei.hisi.piagent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 每个 agent 流的工具注册清单 —— 本基建的核心交付物。
 *
 * <p>清单在每次流启动时解析（{@link #forFlow}），生成 pi 的 {@code --tools}/{@code --exclude-tools}
 * 白名单。规则：
 * <ul>
 *   <li>只读流（日志、架构、RAM、工作台的前三个 LLM 阶段）只拿到 READ 级工具，
 *       不包含任何写文件或执行命令的工具；</li>
 *   <li>写流（工作台 develop/tests/e2e）额外拿 {@code write/edit/bash}，且 pi 的
 *      工作目录被限定在 worktree 内；</li>
 *   <li>git（commit/push）永远不属于任何清单 —— 提交推送由后端执行；</li>
 *   <li>pi 的工具白名单只在启动时生效，会话内不可改，因此清单即权限边界；</li>
 *   <li>清单只管「有哪些工具」，不管「工具落在哪里」——文件类工具能读写哪些目录、bash 能指向哪里，
 *       由工作区护栏（pi 扩展 {@code pi-ext/hisi-workspace-guard.js}，{@link Guard}）兜住：写流的文件类工具只能落在
 *       工作目录里，所有流都不许碰平台自身的路径（{@code PiAgentInstaller.platformPaths()}）。</li>
 * </ul>
 */
public final class FlowToolManifest {

    public enum Level { READ, WRITE, EXEC }

    /**
     * 工作区护栏的模式。2026-12-20 真机：修复流的开发智能体跑出工作区，去解包平台自己的 jar、翻平台目录
     * （只读，没改东西）——工具清单拦不住这种：read / bash 本来就不限路径。
     * <ul>
     *   <li>{@link #WORKSPACE}：写流。工作目录是唯一许读写的范围（文件类工具落到工作目录之外一律拒绝），
     *       bash 命令指向平台自身的目录时拒绝；</li>
     *   <li>{@link #DENY}：只读流。它们的工作目录只是其中一个项目（通用对话的工作目录干脆就是后端的启动目录，
     *       分析时会读多个项目），不设范围，只是文件类工具和 bash 都不许碰平台自身的目录；</li>
     *   <li>{@link #NONE}：没有工具的流（一次性结构化调用），不需要护栏。</li>
     * </ul>
     */
    public enum Guard { NONE, WORKSPACE, DENY }

    /**
     * pi 内置只读工具。codemode 是 QuickJS 沙箱脚本（无文件系统/网络/Node API），
     * 只能调用会话白名单里的工具——它是 pi 1.6 里 MCP 工具的唯一入口，
     * 只读流带上它并不会获得写/执行能力（write/edit/bash 不在清单里）。
     */
    static final List<String> READ_BUILTIN = List.of("read", "grep", "find", "ls", "codemode");
    /** pi 内置写/执行工具（仅写流）。 */
    static final List<String> WRITE_BUILTIN = List.of("write", "edit", "bash");

    /** 架构 ReAct 用到的 MCP 只读工具（对应 ArchAgentToolRegistry 中 MCP 已覆盖的部分）。 */
    static final List<String> ARCH_MCP = List.of(
            "kg_select_scope", "kg_list_projects", "kg_status", "kg_method_detail", "kg_method_by_class",
            "kg_root_entries", "kg_callees_tree", "kg_entry_points", "kg_downstream",
            "kg_affecting", "kg_bridges", "kg_implementations", "kg_dashboard", "kg_dsm",
            "kg_hotspots", "kg_domains", "kg_service_topology", "kg_blast_radius",
            "kg_api_consumers", "kg_backend_deps", "hybrid_search");

    /**
     * 日志分析用到的 MCP 只读工具。
     * {@code kg_list_projects}：{@code hybrid_search} 的描述要求调用前先用它列出项目，所以带 hybrid_search 的清单都得有它。
     */
    static final List<String> LOG_MCP = List.of(
            "hybrid_search", "kg_list_projects", "kg_method_detail", "kg_method_by_class", "kg_root_entries",
            "kg_callees_tree", "kg_entry_points", "kg_downstream", "kg_affecting",
            "kg_bridges", "kg_mybatis_sql", "log_query", "log_report", "log_report_status");

    /** RAM 需求分析用到的 MCP 只读工具（{@code kg_list_projects} 的缘由同上）。 */
    static final List<String> RAM_MCP = List.of(
            "hybrid_search", "kg_list_projects", "kg_method_detail", "kg_method_by_class", "kg_callees_tree",
            "kg_root_entries", "kg_entry_points", "kg_bridges", "kg_mybatis_sql");

    /** 合入分析索引工具：按需取修复 diff / 影响面 / 测试范围明细，不全量塞提示词。 */
    static final List<String> MA_MCP = List.of("ma_diff_files", "ma_impact_entries", "ma_test_scope");

    /** 子代理工具（Piora 内核借鉴 P2）：主代理拆子任务用——只在写流（开发）给，子代理自己的清单里没有（嵌套委托禁掉）。 */
    static final List<String> SUBAGENT_MCP = List.of("subagent_launch", "subagent_send", "subagent_output", "subagent_stop");

    /** 浏览器工具（Piora 内核借鉴 P2）：agent-browser CLI + 系统 Edge/Chrome。给通用对话与开发流。 */
    static final List<String> BROWSER_MCP = List.of("browser_open", "browser_snapshot", "browser_click",
            "browser_type", "browser_screenshot", "browser_close", "browser_wait_for_user");

    /** 计划工具（Piora 内核借鉴 E1/E2）：只在写流（开发）给——模型把方案提交成可审的版本化计划文档。 */
    static final List<String> PLAN_MCP = List.of("plan_submit", "plan_update_steps", "plan_update_goal");

    /** SSH 工具（Piora 内核借鉴 F6）：远程主机执行/文件——只给开发流（部署与远程验证用）。 */
    static final List<String> SSH_MCP = List.of("ssh_exec", "ssh_read", "ssh_write");

    /**
     * 通用对话的只读工具：图谱 + 日志 + APM。APM 只取查询类——发起会话、执行请求、停止会话会动被测应用，
     * 不属于只读清单。
     */
    static final List<String> CHAT_MCP = List.of(
            "hybrid_search", "kg_list_projects", "kg_method_detail", "kg_method_by_class", "kg_root_entries",
            "kg_callees_tree", "kg_entry_points", "kg_bridges", "kg_dashboard", "kg_hotspots",
            "kg_domains", "kg_service_topology", "kg_blast_radius", "kg_api_consumers",
            "log_query", "log_report", "log_report_status",
            "apm_list_traces", "apm_get_trace", "apm_get_report",
            "browser_open", "browser_snapshot", "browser_click", "browser_type", "browser_screenshot",
            "browser_close", "browser_wait_for_user");

    /**
     * 进程内 MCP 服务的工具在 pi 里的前缀：pi 把服务名里除字母、数字、下划线以外的字符归一成下划线
     * （{@code hisi-mcp-inproc → hisi_mcp_inproc}）。
     */
    private static final String MCP_PREFIX = "mcp__" + PiAgentInstaller.MCP_SERVER_NAME.replace('-', '_') + "__";

    private final String flow;
    private final Set<String> tools = new LinkedHashSet<>();
    private final Level maxLevel;
    private final boolean useMcp;
    /**
     * pi 的 {@code --thinking} 档位；{@code null} 表示不传（用模型默认档）。
     * 一次性结构化调用关掉模型思考：思考 token 算在输出预算里，提示词一长正文就为空。
     * 有的网关模型不接受 {@code off}（「该模型始终思考」400/1210），只能降到 {@code low}。
     */
    private final String thinkingLevel;
    private final Guard guard;

    private FlowToolManifest(String flow, List<String> builtin, List<String> mcpTools, Level maxLevel, boolean useMcp,
                             String thinkingLevel) {
        this.flow = flow;
        this.maxLevel = maxLevel;
        this.useMcp = useMcp;
        this.thinkingLevel = thinkingLevel;
        tools.addAll(builtin);
        for (String tool : mcpTools) {
            tools.add(MCP_PREFIX + tool);
        }
        // 有文件类工具才需要护栏：写流锁到工作目录，只读流只是不许碰平台自身的目录
        this.guard = builtin.isEmpty() ? Guard.NONE : maxLevel == Level.EXEC ? Guard.WORKSPACE : Guard.DENY;
    }

    /** 按流类型解析清单。未知流一律按纯只读处理（宁缺毋滥）。 */
    public static FlowToolManifest forFlow(String flow) {
        return switch (flow) {
            case "arch-react" -> new FlowToolManifest(flow, READ_BUILTIN, ARCH_MCP, Level.READ, true, null);
            case "log-analysis" -> new FlowToolManifest(flow, READ_BUILTIN, LOG_MCP, Level.READ, true, null);
            // RAM 对话/需求分析（Piora 内核借鉴 P2）：图谱只读工具 + 浏览器工具（对话里打开网页、看快照）
            case "ram" -> new FlowToolManifest(flow, READ_BUILTIN, join(RAM_MCP, BROWSER_MCP), Level.READ, true, null);
            // v6.0 T2.3：RAM 对话助手也是纯只读——发起/继续/确认分析改在平台页面操作，MCP 不再有任何写工具
            case "chat-read" -> new FlowToolManifest(flow, READ_BUILTIN, CHAT_MCP, Level.READ, true, null);
            case "workbench-read" -> new FlowToolManifest(flow, READ_BUILTIN, RAM_MCP, Level.READ, true, null);
            case WORKBENCH_DEV -> new FlowToolManifest(flow,
                    new ArrayList<>(java.util.stream.Stream.concat(READ_BUILTIN.stream(), WRITE_BUILTIN.stream()).toList()),
                    join(RAM_MCP, MA_MCP, SUBAGENT_MCP, BROWSER_MCP, PLAN_MCP, SSH_MCP), Level.EXEC, true, null);
            // 子代理清单（Piora 内核借鉴 P2）：开发流的全部工具（读写+执行+图谱+合入分析索引），
            // 但不带子代理/计划工具——子代理不能再拆子代理（嵌套委托禁掉）
            case SUBAGENT_DEV -> new FlowToolManifest(flow,
                    new ArrayList<>(java.util.stream.Stream.concat(READ_BUILTIN.stream(), WRITE_BUILTIN.stream()).toList()),
                    join(RAM_MCP, MA_MCP), Level.EXEC, true, null);
            // 修复流 E2E 阶段合入分析失败/超时的兜底：只读工具 + 图谱 + 合入分析索引，
            // 模型按需取数后自己做影响分析、产出测试点（防止内联管道单点异常中断修复流）
            case WORKBENCH_MA -> new FlowToolManifest(flow, READ_BUILTIN, join(RAM_MCP, MA_MCP), Level.READ, true, null);
            // 一次性结构化调用（方案、Spec、任务清单、假设…）：不需要任何工具，模型只负责按提示词作答。
            // 优先关思考（最快）；网关模型不接受 off 时降级 low（见 ONE_SHOT_THINKING）
            case ONE_SHOT -> new FlowToolManifest(flow, List.of(), List.of(), Level.READ, false, "off");
            // 同上，但思考档位用 low：给「该模型始终思考，不支持关闭思考」（网关 400/1210）的模型用——
            // 网关明确接受 low/high/max 档，low 是其中开销最小的一档
            case ONE_SHOT_THINKING -> new FlowToolManifest(flow, List.of(), List.of(), Level.READ, false, "low");
            default -> new FlowToolManifest(flow, READ_BUILTIN, List.of(), Level.READ, false, null);
        };
    }

    private static List<String> join(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private static List<String> join(List<String> a, List<String> b, List<String> c) {
        List<String> out = join(a, b);
        out.addAll(c);
        return out;
    }

    private static List<String> join(List<String> a, List<String> b, List<String> c, List<String> d) {
        List<String> out = join(a, b, c);
        out.addAll(d);
        return out;
    }

    private static List<String> join(List<String> a, List<String> b, List<String> c, List<String> d, List<String> e) {
        List<String> out = join(a, b, c, d);
        out.addAll(e);
        return out;
    }

    private static List<String> join(List<String> a, List<String> b, List<String> c, List<String> d, List<String> e,
                                     List<String> f) {
        List<String> out = join(a, b, c, d, e);
        out.addAll(f);
        return out;
    }

    /** 一次性结构化调用的清单键：无工具、无 MCP、不思考。 */
    public static final String ONE_SHOT = "one-shot";

    /** 一次性结构化调用的回退清单键：无工具、无 MCP，但不关思考（给拒绝关闭思考的模型用）。 */
    public static final String ONE_SHOT_THINKING = "one-shot-thinking";

    /** 工作台开发阶段的清单键：pi 在 worktree 内读写文件、执行命令（编码 agent）。 */
    public static final String WORKBENCH_DEV = "workbench-dev";

    /** 子代理清单键：开发流工具但不带子代理/计划工具（嵌套委托禁掉）。 */
    public static final String SUBAGENT_DEV = "subagent-dev";

    /** 修复流 E2E 阶段合入分析兜底的清单键：模型带只读工具自己完成影响分析。 */
    public static final String WORKBENCH_MA = "workbench-ma";

    public String flow() { return flow; }
    public boolean readOnly() { return maxLevel == Level.READ; }
    public boolean useMcp() { return useMcp; }
    /** 传了 {@code --thinking} 档位时为真：这类流用声明了推理能力的 provider 副本（pi 才会按档位发请求）。 */
    public boolean hasThinkingLevel() { return thinkingLevel != null; }
    /** {@code --thinking} 的档位值（{@code off}/{@code low}/…），不传时为 {@code null}。 */
    public String thinkingLevel() { return thinkingLevel; }
    /** 工作区护栏的模式；启动 pi 时据此带上 {@code --extension} 和两个环境变量（见 PiFlowClient）。 */
    public Guard guard() { return guard; }
    public Set<String> tools() { return Set.copyOf(tools); }

    /** pi --tools 参数：全量白名单（含 mcp__ 前缀条目时 MCP 按白名单过滤）。 */
    public String toolsArg() {
        return String.join(",", tools);
    }

    /** pi --exclude-tools 参数：写流才为空；只读流防御性排除全部写/执行工具（MCP 只有只读工具，保留）。 */
    public String excludeToolsArg() {
        if (readOnly()) {
            return "write,edit,bash,powershell";
        }
        return "powershell";
    }

    /**
     * 生成 pi 启动参数里的工具相关片段。
     *
     * <p>{@code --no-approve}：不信任工作目录里的项目级文件（pi 的扩展、skill、提示模板都从那里自动发现，
     * 被分析的项目或待修复的 worktree 不该因此获得执行代码的机会；需要的 skill 由流显式传入）。
     * 只读流再加 {@code --no-context-files}：不把项目里的 AGENTS.md / CLAUDE.md 读进系统上下文——
     * 那是来自被分析仓库的不可信文本。
     */
    public List<String> cliArgs() {
        List<String> args = new ArrayList<>();
        if (tools.isEmpty()) {
            // 清单里一个工具都没有：整体关掉，不给模型任何动手的机会
            args.add("--no-tools");
        } else {
            args.add("--tools");
            args.add(toolsArg());
            args.add("--exclude-tools");
            args.add(excludeToolsArg());
        }
        if (!useMcp()) {
            args.add("--no-mcp");
        }
        args.add("--no-approve");
        // 关闭技能自动发现（用户级 ~/.agents/skills 与 <agentDir>/skills 全会进系统提示，
        // 声明名单形同虚设）；本流需要的技能仍由显式 --skill 传入，不受影响
        args.add("--no-skills");
        if (readOnly()) {
            args.add("--no-context-files");
        }
        if (thinkingLevel != null) {
            args.add("--thinking");
            args.add(thinkingLevel);
        }
        return args;
    }
}
