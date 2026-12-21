package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * pi 的安装与配置准备。
 *
 * <p>{@link #ensure()}：总开关开启时检查 node（要求 ≥ 22.19，pi 的 engines 约束）与已安装的 pi 版本，
 * 缺失则 npm install 到 {@code piagent.install-dir}（锁定版本）；随后生成：
 * <ul>
 *   <li>{@code <agent-dir>/models.json}：网关 provider，apiKey 用 {@code $HISI_LLM_KEY} 环境插值——
 *       真实密钥由进程启动时注入环境变量，不落盘；</li>
 *   <li>{@code <agent-dir>/mcp.json}：进程内 MCP 服务端（Spring 原生，streamable HTTP，{@code /mcp}）的连接配置，
 *       工具由后端自己的 {@code @McpTool} 方法提供（35 个只读 + 5 个 act_* 接口写工具，每个流按清单取子集）；
 *       普通目录与 act 目录（{@code <agent-dir>-act}）各一份，后者多一个令牌请求头的环境变量引用；</li>
 *   <li>{@code <agent-dir>/settings.json}：pi 自带会话压缩的触发阈值与保留量（上下文管理的第二层）；</li>
 *   <li>{@code <agent-dir>/extensions/hisi-workspace-guard.js}：工作区护栏（pi 扩展），每个带文件工具的流启动 pi 时
 *       用 {@code --extension} 显式加载——文件类工具只能落在本次任务的工作目录里（写流）或不许碰平台自身的目录（只读流），
 *       bash 命令指向平台自身的路径时拒绝；平台自身路径的清单见 {@link #platformPaths()}。</li>
 * </ul>
 */
@Slf4j
@Component
public class PiAgentInstaller {

    private static final String REQUIRED_NODE_MAJOR = "22.19.0";
    private static final String PACKAGE = "@earendil-works/pi-coding-agent";

    private final PiAgentProperties properties;
    private final Environment environment;
    private final com.huawei.hisi.llmgateway.LlmGatewayProperties gatewayProperties;
    private final com.huawei.hisi.skill.SkillCatalog skillCatalog;
    private final ModelCapabilityResolver capabilityResolver;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // 可能被多个流的线程读写（ensureReady 会重入 ensure），要保证可见性
    private volatile Path installDir;
    private volatile Path agentDir;
    /** 探测到的模型上下文窗口与最大输出上限（写入 models.json 并联动压缩阈值与输入预算）。 */
    private volatile ModelCapabilityResolver.Capabilities resolvedCapabilities;
    /** pi 装好、配置写完之后的就绪标志；安装过程中保持 false，流这时调用 ensureReady() 会等 ensure() 结束。 */
    private volatile boolean ready;

    public PiAgentInstaller(PiAgentProperties properties,
                            Environment environment,
                            com.huawei.hisi.llmgateway.LlmGatewayProperties gatewayProperties,
                            com.huawei.hisi.skill.SkillCatalog skillCatalog) {
        this(properties, environment, gatewayProperties, skillCatalog, new ModelCapabilityResolver());
    }

    @Autowired
    public PiAgentInstaller(PiAgentProperties properties,
                            Environment environment,
                            com.huawei.hisi.llmgateway.LlmGatewayProperties gatewayProperties,
                            com.huawei.hisi.skill.SkillCatalog skillCatalog,
                            ModelCapabilityResolver capabilityResolver) {
        this.properties = properties;
        this.environment = environment;
        this.gatewayProperties = gatewayProperties;
        this.skillCatalog = skillCatalog;
        this.capabilityResolver = capabilityResolver != null ? capabilityResolver : new ModelCapabilityResolver();
    }

    /** 最近一次探测到的模型能力上限（未就绪前返回 null）。 */
    public ModelCapabilityResolver.Capabilities resolvedCapabilities() {
        return resolvedCapabilities;
    }

    /**
     * 启动自检。已经装好就同步把配置写完（很快）；需要跑 npm 时（pi 没装）
     * 转后台线程——远端慢网络上 npm 可能跑好几分钟，不能让启动卡在这里。
     */
    @PostConstruct
    void init() {
        if (skipped()) {
            return;
        }
        try {
            installDir = resolve(properties.getInstallDir());
            agentDir = resolve(properties.getAgentDir());
            if (needsNpm()) {
                log.info("[PiAgent] pi 未安装：转入后台执行，不阻塞启动（首次有流要用时会等它完成）");
                Thread worker = new Thread(this::ensure, "pi-agent-install");
                worker.setDaemon(true);
                worker.start();
                return;
            }
        } catch (Exception e) {
            log.error("[PiAgent] 安装目录不可用: {}", e.getMessage());
            installDir = null;
            return;
        }
        ensure();
    }

    /** 自检与安装：已就绪直接返回；否则装 pi、生成配置，全部完成才置就绪。 */
    public synchronized void ensure() {
        if (skipped() || ready()) {
            return;
        }
        try {
            installDir = resolve(properties.getInstallDir());
            agentDir = resolve(properties.getAgentDir());
            Files.createDirectories(installDir);

            checkNode();
            ensurePackage();
            resolvedCapabilities = capabilityResolver.resolve(
                    properties.getModelBaseUrl(), properties.getModelId(), installDir);
            writeConfig(agentDir);
            ready = true;
            log.info("[PiAgent] 就绪: cli={} agentDir={}", cliEntry(), agentDir);
        } catch (Exception e) {
            // 安装失败不阻断启动；但所有 agent 流都依赖 pi，装好之前它们都不可用——
            // 下一次有流要用 pi 时 ensureReady() 会再装一次，不需要重启后端
            log.error("[PiAgent] 安装/初始化失败，pi 相关功能在装好之前不可用（下次执行时会自动重试）: {}", e.getMessage());
            ready = false;
            installDir = null;
        }
    }

    /** 总开关关闭、或测试上下文（@SpringBootTest + test profile）时不安装、不写配置。 */
    private boolean skipped() {
        if (!properties.isEnabled()) {
            log.info("[PiAgent] 未启用，跳过安装");
            return true;
        }
        for (String profile : environment.getActiveProfiles()) {
            if ("test".equals(profile)) {
                log.info("[PiAgent] test profile，跳过安装");
                return true;
            }
        }
        return false;
    }

    /** 需要跑 npm 的情况只有一种：pi 没装好（或上次没装完）。 */
    private boolean needsNpm() {
        return !piInstalled();
    }

    /**
     * 流要用 pi 之前调：已就绪直接返回；启动时没装上、或后台安装还在进行，就在这里等它装完。
     * 总开关关着时不重试。
     */
    public void ensureReady() {
        if (!ready() && properties.isEnabled()) {
            ensure();
        }
    }

    /** pi CLI 入口（node 直跑包内 bundle，跨平台、不依赖 PATH）。 */
    public Path cliEntry() {
        return installDir.resolve("node_modules").resolve(PACKAGE).resolve("dist").resolve("bundle").resolve("cli.js");
    }

    public Path agentDir() { return agentDir; }

    public boolean ready() { return ready; }

    /** skill 名 → pi skills 目录下的路径（供会话按声明装配 {@code --skill}）。 */
    public Path skillPath(String name) {
        return agentDir.resolve("skills").resolve(name);
    }

    private void checkNode() {
        String version = run(List.of("node", "-v"));
        if (version == null) {
            throw new IllegalStateException("未检测到 node（pi 需要 node >= " + REQUIRED_NODE_MAJOR + "）");
        }
        if (compareVersions(version.trim().replaceFirst("^v", ""), REQUIRED_NODE_MAJOR) < 0) {
            throw new IllegalStateException("node 版本过低：" + version + "（pi 需要 >= " + REQUIRED_NODE_MAJOR + "）");
        }
    }

    private void ensurePackage() throws Exception {
        if (piInstalled()) {
            return;
        }
        Path packageDir = installDir.resolve("node_modules").resolve(PACKAGE);
        // 包目录在但入口不在（装到一半被打断）、或版本不对：npm 会认为已满足而什么都不做，先删掉再装
        if (Files.exists(packageDir)) {
            deleteRecursively(packageDir);
        }
        log.info("[PiAgent] 安装 {}@{} 到 {}", PACKAGE, properties.getPackageVersion(), installDir);
        // Windows 上 npm 是 npm.cmd，ProcessBuilder 不能直接执行，需带扩展名
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String npm = windows ? "npm.cmd" : "npm";
        String output = run(List.of(npm, "install",
                "--prefix", installDir.toString(),
                "--no-save", "--no-audit", "--no-fund", "--loglevel", "error",
                "--registry", properties.getRegistry(),
                PACKAGE + "@" + properties.getPackageVersion()));
        if (output == null) {
            throw new IllegalStateException("npm install 失败（查看后端日志）");
        }
        if (!Files.exists(cliEntry())) {
            throw new IllegalStateException("npm install 已结束但 pi 入口不存在：" + cliEntry());
        }
    }

    /** pi 本体是否装好：包版本与锁定版本一致，且 CLI 入口在。 */
    private boolean piInstalled() {
        return installDir != null && isInstalled(installDir.resolve("node_modules").resolve(PACKAGE).resolve("package.json"),
                cliEntry(), properties.getPackageVersion(), objectMapper);
    }

    /**
     * 装好的判据：包版本与锁定版本一致，且 CLI 入口文件在。
     * 只看 package.json 不够——装到一半被打断时它可能已经落下，而入口还没有。
     */
    static boolean isInstalled(Path packageJson, Path cliEntry, String expectedVersion, ObjectMapper objectMapper) {
        if (!Files.exists(cliEntry)) {
            return false;
        }
        try {
            Map<?, ?> meta = objectMapper.readValue(Files.readString(packageJson), Map.class);
            return expectedVersion.equals(String.valueOf(meta.get("version")));
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 两个 provider 指向同一个网关模型：
     * <ul>
     *   <li>{@code <model-provider>}：不声明推理能力，pi 不发 thinking 参数，思考与否由网关默认决定（agent 会话用）；</li>
     *   <li>{@code <model-provider>-nothink}：声明 {@code reasoning: true}，配合 {@code --thinking off} 时 pi 会显式
     *       发送 {@code thinking: disabled}——一次性结构化调用用，思考 token 算在输出预算里，不关掉正文容易被挤空。</li>
     * </ul>
     */
    static final String NO_THINK_PROVIDER_SUFFIX = "-nothink";

    /**
     * models.json 里 provider 的名字。对外没有含义（models.json 与 --model 引用都从这里派生，
     * 改名不会破坏任何东西），所以不做配置项，省一个需要解释的开关。
     */
    static final String MODEL_PROVIDER = "hisi-gw";

    /**
     * 把 pi 需要的全部配置写进一个配置目录：models.json、settings.json、skills，以及按是否带用户令牌定制的 mcp.json。
     * 普通目录与 act 目录的内容只差 mcp.json 里有没有令牌请求头。
     */
    private void writeConfig(Path dir) throws Exception {
        Files.createDirectories(dir);
        writeModelsJson(dir);
        writeMcpJson(dir);
        writeSettingsJson(dir, properties.getContext(), resolvedCapabilities, objectMapper);
        syncSkills(dir);
        copyResource(new org.springframework.core.io.ClassPathResource("pi-ext/" + GUARD_EXTENSION_FILE, getClass().getClassLoader()),
                guardExtensionIn(dir));
    }

    /** 工作区护栏扩展的文件名（classpath:pi-ext/ 下的同名资源）。 */
    public static final String GUARD_EXTENSION_FILE = "hisi-workspace-guard.js";

    /** 护栏扩展在某个配置目录里的位置。 */
    static Path guardExtensionIn(Path dir) {
        return dir.resolve("extensions").resolve(GUARD_EXTENSION_FILE);
    }

    /** 工作区护栏扩展在本实例配置目录里的位置；带文件工具的流启动 pi 时用 --extension 显式加载它。 */
    public Path guardExtension() {
        return agentDir == null ? null : guardExtensionIn(agentDir);
    }

    /**
     * 平台自身的路径：agent 的文件类工具不许碰（只读流），bash 命令指向它们时拒绝（写流）。
     * 平台主目录（{@code <user.home>/.hisi-devtool}：库、密钥、各实例的 pi 配置、工作台的 worktree）、
     * pi 的安装目录与配置目录、程序包（跑 jar 时是 jar 文件本身，从 classes 目录起时是这个目录）、
     * 启动目录里的本地配置（{@code .env.local} / {@code .env} / {@code config/}，本地密钥在这里）。
     * 启动目录本身不整个算进来：项目常常就放在它下面，而里面要护的只有这几个文件。
     * 落在别的平台路径里面的不再单列（{@code .hisi-devtool/pi-agent} 已被 {@code .hisi-devtool} 覆盖）。
     */
    public List<Path> platformPaths() {
        return platformPaths(agentDir, installDir);
    }

    static List<Path> platformPaths(Path agentDir, Path installDir) {
        java.util.LinkedHashSet<Path> candidates = new java.util.LinkedHashSet<>();
        candidates.add(Path.of(System.getProperty("user.home", ""), ".hisi-devtool"));
        Path launchDir = Path.of(System.getProperty("user.dir", "."));
        for (String local : List.of(".env.local", ".env", "config")) {
            candidates.add(launchDir.resolve(local));
        }
        Path codeSource = codeSourcePath();
        if (codeSource != null) {
            candidates.add(codeSource);
        }
        if (installDir != null) {
            candidates.add(installDir);
        }
        if (agentDir != null) {
            candidates.add(agentDir);
        }
        List<Path> all = candidates.stream().map(p -> p.toAbsolutePath().normalize())
                // 只认本机文件系统上的路径，盘符根目录不算（「平台自身的路径」套不住一整个盘；见 codeSourcePath）
                .filter(p -> p.getFileSystem() == java.nio.file.FileSystems.getDefault() && !p.equals(p.getRoot()))
                .toList();
        List<Path> out = new ArrayList<>();
        for (Path path : all) {
            boolean covered = all.stream().anyMatch(other -> !other.equals(path) && path.startsWith(other));
            if (!covered && !out.contains(path)) {
                out.add(path);
            }
        }
        return List.copyOf(out);
    }

    /**
     * 智能体自己要读的目录（技能目录）：护栏对只读的文件类工具放开它们（见 pi-ext/hisi-workspace-guard.js）。
     * 技能装在 {@code <配置目录>/skills/<名字>} 下时给整个 skills 目录（智能体会先 ls 它看有哪些）。落在别的里面的不再单列。
     */
    static List<Path> readableKits(List<Path> skillPaths) {
        if (skillPaths == null || skillPaths.isEmpty()) {
            return List.of();
        }
        List<Path> all = skillPaths.stream().filter(java.util.Objects::nonNull)
                .map(PiAgentInstaller::kitRoot)
                .map(p -> p.toAbsolutePath().normalize()).distinct().toList();
        List<Path> out = new ArrayList<>();
        for (Path path : all) {
            boolean covered = all.stream().anyMatch(other -> !other.equals(path) && path.startsWith(other));
            if (!covered && !out.contains(path)) {
                out.add(path);
            }
        }
        return List.copyOf(out);
    }

    private static Path kitRoot(Path skillPath) {
        Path parent = skillPath.getParent();
        return parent != null && parent.getFileName() != null && "skills".equals(parent.getFileName().toString()) ? parent : skillPath;
    }

    /** 程序包：跑 jar 时是 jar 文件本身，从 classes 目录起时就是这个目录；取不到、或取出来的不是本机文件系统上的路径，返回 null。 */
    private static Path codeSourcePath() {
        try {
            Path file = localFilePath(
                    PiAgentInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return file == null ? null : file.toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把代码来源还原成本机文件系统上的路径：{@code file:} 直接用；{@code jar:file:/…/x.jar!/…} 和 Spring Boot 可执行 jar 的
     * {@code jar:nested:file:/…/x.jar/!BOOT-INF/classes/!/} 取外层的 jar 文件；别的形式返回 null。
     * 不能直接 {@code Path.of(uri)}：2026-12-21 真机上，jar 包里的类来源被解析成了 zip 文件系统里的根目录「/」，
     * 换成 Windows 路径就是盘符根 C:\——整个 C 盘被当成了「平台自身的目录」，需求分析的智能体连项目根目录都 ls 不了。
     */
    static Path localFilePath(java.net.URI location) {
        if (location == null) {
            return null;
        }
        String text = location.toString();
        int bang = text.indexOf('!');
        if (bang > 0) {
            text = text.substring(0, bang);
        }
        for (String wrapper : List.of("jar:", "nested:")) {
            if (text.startsWith(wrapper)) {
                text = text.substring(wrapper.length());
            }
        }
        java.net.URI uri = java.net.URI.create(text);
        if (!"file".equalsIgnoreCase(uri.getScheme()) || uri.isOpaque()) {
            return null;
        }
        return Path.of(uri);
    }

    private void writeModelsJson(Path dir) throws Exception {
        Map<String, Object> models = Map.of("providers", Map.of(
                MODEL_PROVIDER, provider(false),
                MODEL_PROVIDER + NO_THINK_PROVIDER_SUFFIX, provider(true)));
        Files.writeString(dir.resolve("models.json"),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(models), StandardCharsets.UTF_8);
    }

    private Map<String, Object> provider(boolean reasoning) {
        // 网关开启时 pi 走本机回环代理（统一限流与 429 冷却），上游地址留在 piagent.model-base-url；
        // 关闭时 pi 直连上游（回退开关）
        String baseUrl = gatewayProperties.isProxyEnabled()
                ? backendBaseUrl() + "/api/llm-proxy"
                : properties.getModelBaseUrl();
        ModelCapabilityResolver.Capabilities cap = resolvedCapabilities != null
                ? resolvedCapabilities
                : new ModelCapabilityResolver.Capabilities(
                        ModelCapabilityResolver.DEFAULT_CONTEXT_WINDOW,
                        ModelCapabilityResolver.DEFAULT_MAX_TOKENS, "fallback");
        Map<String, Object> modelEntry = new LinkedHashMap<>();
        modelEntry.put("id", properties.getModelId());
        modelEntry.put("contextWindow", cap.contextWindow());
        modelEntry.put("maxTokens", cap.maxTokens());
        if (reasoning) {
            modelEntry.put("reasoning", true);
        }
        return Map.of(
                "baseUrl", baseUrl,
                "api", "anthropic-messages",
                "apiKey", "$HISI_LLM_KEY",
                "models", List.of(modelEntry));
    }

    /**
     * mcp.json 里只有进程内 MCP 服务端（Spring 原生，streamable HTTP）。
     * v6.0 T2.3 已整体下线 act_* 写工具与用户令牌管道，此处绝不声明任何令牌请求头或环境变量引用。
     */
    private void writeMcpJson(Path dir) throws Exception {
        Map<String, Object> mcp = Map.of("mcpServers",
                Map.of(MCP_SERVER_NAME, inprocServerEntry(backendBaseUrl() + "/mcp")));
        Files.writeString(dir.resolve("mcp.json"),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(mcp), StandardCharsets.UTF_8);
    }

    /** mcp.json 里进程内 MCP 服务的名字；pi 给它的工具加前缀 {@code mcp__<名字>_ 归一化>_}（见 FlowToolManifest）。 */
    public static final String MCP_SERVER_NAME = "hisi-mcp-inproc";

    /** 进程内 MCP 服务的 mcp.json 条目（纯只读/无用户令牌请求头）。 */
    static Map<String, Object> inprocServerEntry(String url) {
        Map<String, Object> entry = new java.util.LinkedHashMap<>();
        entry.put("type", "streamable-http");
        entry.put("url", url);
        return entry;
    }

    /** MCP 服务回头调后端用的地址：端口跟着 server.port 走，换端口启动时工具不会打到别的实例上。 */
    String backendBaseUrl() {
        return "http://localhost:" + environment.getProperty("server.port", "8080");
    }

    /**
     * 把仓库里的 skill（{@code classpath:pi-skills/&lt;name&gt;/SKILL.md}，清单见
     * {@link com.huawei.hisi.agentbase.AgentRegistry}）同步到 pi 的 skills 目录。
     * 已不在声明里的旧 skill 一并删掉：skill 名会出现在系统提示词里，留着过期的会误导模型。
     */
    private void syncSkills(Path dir) throws Exception {
        Path skillsDir = dir.resolve("skills");
        Files.createDirectories(skillsDir);
        java.util.Set<String> kept = new java.util.TreeSet<>();
        for (com.huawei.hisi.agentbase.AgentRegistry.ReactAgent agent
                : com.huawei.hisi.agentbase.AgentRegistry.agents().values()) {
            for (String name : agent.skills()) {
                kept.add(name);
                // 启动校验：声明引用的技能必须在单一事实源（SkillCatalog）里存在
                if (skillCatalog.get(name) == null) {
                    log.error("[PiAgent] skill 未注册: {}（AgentRegistry 声明了它，但 pi-skills 目录里没有）", name);
                }
                org.springframework.core.io.Resource resource = new org.springframework.core.io.ClassPathResource(
                        "pi-skills/" + name + "/SKILL.md", getClass().getClassLoader());
                if (!resource.exists()) {
                    log.error("[PiAgent] skill 文件缺失: pi-skills/{}/SKILL.md（声明里引用了它）", name);
                    continue;
                }
                copyResource(resource, skillsDir.resolve(name).resolve("SKILL.md"));
            }
        }
        try (java.util.stream.Stream<Path> existing = Files.list(skillsDir)) {
            for (Path old : (Iterable<Path>) existing.filter(Files::isDirectory)::iterator) {
                if (!kept.contains(old.getFileName().toString())) {
                    deleteRecursively(old);
                    log.info("[PiAgent] 移除已下线的 skill: {}", old.getFileName());
                }
            }
        }
        log.info("[PiAgent] 同步 skills：{}", kept);
    }

    /** 资源可能在 jar 里（getFile 会失败）：一律按流复制。 */
    private void copyResource(org.springframework.core.io.Resource source, Path target) throws Exception {
        Files.createDirectories(target.getParent());
        Files.deleteIfExists(target);
        try (java.io.InputStream in = source.getInputStream()) {
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteRecursively(Path dir) throws Exception {
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(path);
            }
        }
    }

    static void writeSettingsJson(Path agentDir, PiAgentProperties.Context context, ObjectMapper objectMapper) throws Exception {
        writeSettingsJson(agentDir, context, null, objectMapper);
    }

    static void writeSettingsJson(Path agentDir,
                                  PiAgentProperties.Context context,
                                  ModelCapabilityResolver.Capabilities capabilities,
                                  ObjectMapper objectMapper) throws Exception {
        Path file = agentDir.resolve("settings.json");
        Map<String, Object> settings = new LinkedHashMap<>();
        if (Files.exists(file)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> existing = objectMapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            settings.putAll(existing);
        }
        int reserveTokens = ModelCapabilityResolver.effectiveCompactionReserveTokens(
                context.getCompactionReserveTokens(), capabilities);
        int keepRecentTokens = ModelCapabilityResolver.effectiveCompactionKeepRecentTokens(
                context.getCompactionKeepRecentTokens(), reserveTokens, capabilities);
        settings.put("compaction", Map.of(
                "enabled", true,
                "reserveTokens", reserveTokens,
                "keepRecentTokens", keepRecentTokens));
        Files.writeString(file,
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(settings), StandardCharsets.UTF_8);
    }

    private Path resolve(String raw) {
        String value = raw;
        if (value.startsWith("${user.home}")) {
            value = value.replace("${user.home}", System.getProperty("user.home"));
        }
        value = environment.resolvePlaceholders(value);
        return Path.of(value).toAbsolutePath().normalize();
    }

    /** 跑命令并返回输出；失败返回 null 并把输出记到日志。 */
    private String run(List<String> command) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                    if (output.length() > 200_000) {
                        output.delete(0, output.length() - 200_000);
                    }
                }
            }
            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                log.error("[PiAgent] 命令超时: {}", String.join(" ", command));
                return null;
            }
            if (process.exitValue() != 0) {
                log.error("[PiAgent] 命令失败 exit={}: {}\n{}", process.exitValue(),
                        String.join(" ", command), output);
                return null;
            }
            return output.toString();
        } catch (Exception e) {
            log.error("[PiAgent] 命令执行异常: {}", e.getMessage());
            return null;
        }
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int length = Math.max(pa.length, pb.length);
        for (int i = 0; i < length; i++) {
            int va = i < pa.length ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return 0;
    }
}
