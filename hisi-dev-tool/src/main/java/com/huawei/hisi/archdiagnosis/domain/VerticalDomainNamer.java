package com.huawei.hisi.archdiagnosis.domain;

import com.huawei.hisi.knowledgegraph.aggregation.llm.DeepseekJsonClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 垂直领域命名（LLM 消歧 + SQLite 缓存）。
 *
 * <p>只做「命名」——复合词拆分、缩写还原、中文名，不改变领域边界（不合并、不拆分）。
 * 命名结果按领域词缓存到 SQLite，复用 {@link DeepseekJsonClient}（json_object 强制）；
 * LLM 失败回退领域词原文。「实时生成/刷新」时清空缓存重算。</p>
 *
 * <p>带项目背景命名（{@link ProjectContext}）：同一个词在不同业务里含义不同——Room 在会议室预订系统里是
 * 「会议室」、在酒店系统里是「客房」。2026-12-20 最终轮只凭领域词和分层角色，把会议室项目的 Room
 * 命名成了「客房域」；缓存又是按词全局共用的，一个项目命过名别的项目直接复用。现在提示词里带项目说明，
 * 缓存键按项目分开。</p>
 */
@Slf4j
@Service
public class VerticalDomainNamer {

    private final DeepseekJsonClient deepseekJsonClient;
    private final JdbcTemplate jdbcTemplate;

    public VerticalDomainNamer(DeepseekJsonClient deepseekJsonClient, JdbcTemplate jdbcTemplate) {
        this.deepseekJsonClient = deepseekJsonClient;
        this.jdbcTemplate = jdbcTemplate;
    }

    static final String SYSTEM_PROMPT = """
        你是 Java 项目的领域命名专家。给定一个垂直领域的领域词（从类名剥离技术后缀得到，如 Order、Payment、UserAuth），
        为它给出简洁准确的中文领域名。约束：
        - 只命名，不改变领域边界、不合并、不拆分领域
        - 复合词拆分还原：如 OrderPayment → 「订单支付域」、UserAuth → 「用户认证域」
        - 常见缩写还原：如 Acct → 账户、Ord → 订单、Cfg/Config → 配置、Mgmt → 管理
        - 中文名简短（2~6 字），以「域」字结尾（如「订单域」）
        - 词义以项目背景为准：同一个词在不同业务里含义不同（Room 在会议室预订系统里是「会议室」、在酒店系统里是
          「客房」；Book 是「预订」还是「图书」）。给了项目背景和成员类时按它们判断，不要套最常见的含义
        - 确实无法判断时，name 原样回显领域词原文
        """;

    /** LLM 结构化输出目标。 */
    public record DomainNameItem(String word, String name) {}
    public record DomainNameGrouping(List<DomainNameItem> items) {}

    /**
     * 命名用的项目背景。
     *
     * @param scope 缓存键前缀（项目路径）：命名结果按项目分开缓存，同一个词在别的项目里命过名也不复用
     * @param background 写进提示词的项目背景（目录名 + README 开头的一段）
     */
    public record ProjectContext(String scope, String background) {
        public static final ProjectContext NONE = new ProjectContext("", "");

        /** 第一个项目的目录名 + README 开头；没有项目路径时是没有背景的空上下文。 */
        public static ProjectContext of(List<String> projectPaths) {
            if (projectPaths == null || projectPaths.isEmpty()) {
                return NONE;
            }
            String first = projectPaths.get(0);
            String background = "项目目录名: " + fileNameOf(V8Identity.fsPath(first));
            String readme = readmeExcerpt(V8Identity.javaPath(first));
            if (!readme.isEmpty()) {
                background += "\n项目说明（README 开头）: " + readme;
            }
            return new ProjectContext(first, background);
        }

        static String fileNameOf(String path) {
            String normalized = path.replace('\\', '/');
            return normalized.substring(normalized.lastIndexOf('/') + 1);
        }

        /** README.md 开头的一段（去掉 markdown 符号，最多 {@value #README_MAX_CHARS} 字）；读不到返回空串。 */
        static String readmeExcerpt(Path root) {
            try (Stream<Path> files = Files.list(root)) {
                Optional<Path> readme = files.filter(p -> {
                    String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    return name.startsWith("readme") && name.endsWith(".md");
                }).findFirst();
                return readme.isEmpty() ? "" : excerptOf(Files.readString(readme.get()));
            } catch (IOException | RuntimeException e) {
                return "";
            }
        }

        static final int README_MAX_CHARS = 600;

        static String excerptOf(String markdown) {
            String text = markdown.lines()
                    .map(VerticalDomainNamer.ProjectContext::plainLine)
                    .filter(line -> !line.isEmpty())
                    .collect(Collectors.joining(" "));
            return text.length() > README_MAX_CHARS ? text.substring(0, README_MAX_CHARS) + "…" : text;
        }

        /** 去掉标题符号、图片、链接语法（保留链接文字）、加粗、行内代码和 HTML 标签。 */
        private static String plainLine(String line) {
            return line.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "")
                    .replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                    .replaceAll("<[^>]+>", "")
                    .replaceAll("[#*_`>]", "")
                    .trim();
        }
    }

    /** 命名领域（没有项目背景，缓存键不带项目）：缓存优先，miss 走 LLM 批量命名，失败回退领域词原文。 */
    public List<VerticalDomain> nameDomains(List<VerticalDomain> domains) {
        return nameDomains(domains, ProjectContext.NONE);
    }

    /** 命名领域，带项目背景；缓存键按项目分开。 */
    public List<VerticalDomain> nameDomains(List<VerticalDomain> domains, ProjectContext context) {
        if (domains == null || domains.isEmpty()) {
            return domains == null ? List.of() : domains;
        }
        ProjectContext ctx = context == null ? ProjectContext.NONE : context;
        Map<String, String> names = new HashMap<>();
        List<VerticalDomain> misses = new ArrayList<>();
        for (VerticalDomain domain : domains) {
            String cached = lookup(cacheKey(ctx.scope(), domain.domainWord()));
            if (cached != null) {
                names.put(domain.domainWord(), cached);
            } else {
                misses.add(domain);
            }
        }
        names.putAll(resolveNames(misses, ctx));

        List<VerticalDomain> result = new ArrayList<>();
        for (VerticalDomain domain : domains) {
            result.add(domain.withName(names.getOrDefault(domain.domainWord(), domain.domainWord())));
        }
        return result;
    }

    /** 缓存键：有项目范围时「项目路径|领域词」，没有时就是领域词（和以前一样）。 */
    static String cacheKey(String scope, String word) {
        return scope == null || scope.isBlank() ? word : scope + "|" + word;
    }

    /** 清空命名缓存（「实时生成/刷新」时重算）。 */
    public void clearCache() {
        try {
            jdbcTemplate.update("DELETE FROM vertical_domain_name");
        } catch (Exception e) {
            log.warn("[VerticalDomainNamer] 清缓存失败: {}", e.getMessage());
        }
    }

    /** 批量 LLM 命名未命中领域；返回 word → name（LLM 未覆盖者由调用方回退原文）。 */
    private Map<String, String> resolveNames(List<VerticalDomain> domains, ProjectContext context) {
        if (domains.isEmpty()) {
            return Map.of();
        }
        DomainNameGrouping grouping =
            deepseekJsonClient.chatJson(SYSTEM_PROMPT, buildPrompt(domains, context), DomainNameGrouping.class);
        Map<String, String> result = new HashMap<>();
        if (grouping != null && grouping.items() != null) {
            for (DomainNameItem item : grouping.items()) {
                if (item.word() == null || item.word().isBlank()) {
                    continue;
                }
                String name = item.name() == null || item.name().isBlank() ? item.word() : item.name();
                result.put(item.word(), name);
                store(cacheKey(context.scope(), item.word()), name);
            }
        }
        return result;
    }

    /** 每个领域最多列几个成员类给模型看。 */
    static final int MAX_MEMBERS_PER_DOMAIN = 8;

    private String buildPrompt(List<VerticalDomain> domains, ProjectContext context) {
        StringBuilder sb = new StringBuilder();
        if (context != null && context.background() != null && !context.background().isBlank()) {
            sb.append("项目背景（判断词义以此为准）：\n").append(context.background()).append("\n\n");
        }
        sb.append("请为以下垂直领域词命名（中文领域名）：\n");
        for (VerticalDomain domain : domains) {
            sb.append("- 领域词: ").append(domain.domainWord())
              .append("（分层角色: ").append(String.join("/", domain.roles()));
            List<String> members = domain.members().stream()
                    .map(ClassRoleRecord::className)
                    .map(VerticalDomainNamer.ProjectContext::fileNameOf)
                    .distinct()
                    .limit(MAX_MEMBERS_PER_DOMAIN)
                    .toList();
            if (!members.isEmpty()) {
                sb.append("；成员类: ").append(String.join(", ", members));
            }
            sb.append("）\n");
        }
        sb.append("\n只输出一个 JSON 对象，格式：{\"items\":[{\"word\":\"领域词\",\"name\":\"中文名\"}]}，")
          .append("覆盖输入的全部领域词，不要遗漏、不要重复、不要 markdown、不要解释。");
        return sb.toString();
    }

    private String lookup(String word) {
        try {
            List<String> names = jdbcTemplate.query(
                "SELECT name FROM vertical_domain_name WHERE domain_word = ?",
                (RowMapper<String>) (rs, rowNum) -> rs.getString(1), word);
            return names.isEmpty() ? null : names.get(0);
        } catch (Exception e) {
            log.warn("[VerticalDomainNamer] 读缓存失败 {}: {}", word, e.getMessage());
            return null;
        }
    }

    private void store(String word, String name) {
        try {
            jdbcTemplate.update(
                "INSERT OR REPLACE INTO vertical_domain_name (domain_word, name) VALUES (?, ?)",
                word, name);
        } catch (Exception e) {
            log.warn("[VerticalDomainNamer] 写缓存失败 {}: {}", word, e.getMessage());
        }
    }
}
