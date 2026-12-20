package com.huawei.hisi.workbench.service.stage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 给 Spec 阶段读的「接口契约参考」（2026-12-20 拍板 D）：README 里写明的接口说明、现有测试里对接口的调用与
 * 状态码断言。只做确定性的文本抽取，不调模型；抽不到就返回空列表，Spec 照旧只看接口清单。
 *
 * <p>真机上 Spec 用例的质量问题集中在这里：期望的状态码与接口契约不符、假设库里已有 id=1 的数据。
 * 把项目自己写下来的契约摆到模型面前，比在提示词里反复强调「不要臆造」管用。</p>
 */
final class ApiContracts {

    private static final int MAX_README_LINES = 50;
    private static final int MAX_TEST_LINES = 40;
    private static final int MAX_LINE_CHARS = 240;
    /** 一个请求调用之后，往下这么多字符之内找它对应的状态码断言（遇到下一个请求调用就停）。 */
    private static final int STATUS_WINDOW = 700;

    private static final Pattern METHOD = Pattern.compile("(?i)\\b(GET|POST|PUT|DELETE|PATCH)\\b");
    /** 以 / 开头的路径；排除 {@code </a>} 这种标签和 {@code and/or} 这种写法。 */
    private static final Pattern PATH = Pattern.compile("(?<![A-Za-z0-9_./-])(/[A-Za-z0-9{}_*.\\-/]+)(?![A-Za-z0-9_>])");
    private static final Pattern URL_HOST = Pattern.compile("https?://[^/\\s`\"')+]+");
    /** MockMvc 的请求构造、RestTemplate 的 getForEntity / postForObject：方法名 + 第一个参数是以 / 开头的路径。 */
    private static final Pattern REQUEST_CALL = Pattern.compile(
            "\\b(get|post|put|delete|patch)(?:ForEntity|ForObject)?\\s*\\(\\s*\"(/[^\"\\s]+)\"");
    private static final Pattern TEST_METHOD = Pattern.compile("(?:public\\s+)?void\\s+(\\w+)\\s*\\(");
    private static final Pattern MOCKMVC_STATUS = Pattern.compile(
            "status\\(\\)\\s*\\.\\s*(is\\w*)\\s*\\(\\s*(?:HttpStatus\\.(\\w+)|(\\d{3}))?\\s*\\)");
    private static final Pattern REST_STATUS = Pattern.compile(
            "HttpStatus\\.(\\w+)|isEqualTo\\(\\s*(\\d{3})\\s*\\)");
    private static final Map<String, String> STATUS_NAMES = Map.ofEntries(
            Map.entry("OK", "200"), Map.entry("CREATED", "201"), Map.entry("ACCEPTED", "202"),
            Map.entry("NOCONTENT", "204"), Map.entry("BADREQUEST", "400"), Map.entry("UNAUTHORIZED", "401"),
            Map.entry("FORBIDDEN", "403"), Map.entry("NOTFOUND", "404"), Map.entry("CONFLICT", "409"),
            Map.entry("INTERNALSERVERERROR", "500"));

    private ApiContracts() {
    }

    /** README 接口说明在前、现有测试在后；都抽不到时为空。 */
    static List<String> collect(Path project) {
        Set<String> out = new LinkedHashSet<>();
        out.addAll(readmeLines(project));
        out.addAll(testLines(project));
        return new ArrayList<>(out);
    }

    // ──────────────────────────── README ────────────────────────────

    /** README 里同时出现 HTTP 方法与路径的行（接口表格的行、带方法的列表项、curl 示例都在内）。 */
    static List<String> readmeLines(Path project) {
        List<String> out = new ArrayList<>();
        for (Path doc : readmeFiles(project)) {
            List<String> lines;
            try {
                lines = Files.readAllLines(doc, StandardCharsets.UTF_8);
            } catch (IOException | java.io.UncheckedIOException e) {
                continue;
            }
            for (int i = 0; i < Math.min(lines.size(), 600) && out.size() < MAX_README_LINES; i++) {
                String line = lines.get(i).trim();
                if (line.length() < 8 || !METHOD.matcher(line).find()) {
                    continue;
                }
                if (!PATH.matcher(URL_HOST.matcher(line).replaceAll("")).find()) {
                    continue;
                }
                out.add(doc.getFileName() + "：" + truncate(line));
            }
        }
        return out;
    }

    private static List<Path> readmeFiles(Path project) {
        List<Path> docs = new ArrayList<>();
        try (Stream<Path> root = Files.list(project)) {
            root.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("readme")
                            && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted().forEach(docs::add);
        } catch (IOException ignored) {
            // 项目目录读不了：没有 README 可读
        }
        Path docsDir = project.resolve("docs");
        if (Files.isDirectory(docsDir)) {
            try (Stream<Path> listed = Files.list(docsDir)) {
                listed.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                        .sorted().limit(8).forEach(docs::add);
            } catch (IOException ignored) {
                // docs 目录读不了：只用根目录的 README
            }
        }
        return docs.size() > 10 ? new ArrayList<>(docs.subList(0, 10)) : docs;
    }

    // ──────────────────────────── 现有测试 ────────────────────────────

    /** 测试代码里对接口的调用，带上它所在测试方法断言的状态码：{@code BookControllerTest#create_returns201：POST /api/books → 201}。 */
    static List<String> testLines(Path project) {
        Path testRoot = project.resolve("src/test/java");
        if (!Files.isDirectory(testRoot)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(testRoot)) {
            walk.filter(p -> p.toString().endsWith(".java")).sorted().limit(400).forEach(files::add);
        } catch (IOException e) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Path file : files) {
            if (out.size() >= MAX_TEST_LINES) {
                break;
            }
            String text = readText(file);
            if (text == null) {
                continue;
            }
            String className = file.getFileName().toString().replace(".java", "");
            Matcher call = REQUEST_CALL.matcher(text);
            while (call.find() && out.size() < MAX_TEST_LINES) {
                String verb = call.group(1).toUpperCase(Locale.ROOT);
                String test = enclosingMethod(text, call.start());
                String status = statusAfter(text, call.toMatchResult().end());
                out.add(className + "#" + test + "：" + verb + " " + call.group(2)
                        + (status == null ? "（未断言状态码）" : " → " + status));
            }
        }
        return new ArrayList<>(out);
    }

    /** 这个请求调用所在的测试方法名（往前找最近的 {@code void xxx(}）；找不到时为「?」。 */
    private static String enclosingMethod(String text, int position) {
        Matcher methods = TEST_METHOD.matcher(text.substring(0, position));
        String name = null;
        while (methods.find()) {
            name = methods.group(1);
        }
        return name == null ? "?" : name;
    }

    /** 请求调用之后、下一个请求调用或下一个测试方法之前，第一次出现的状态码断言。 */
    private static String statusAfter(String text, int from) {
        Matcher next = REQUEST_CALL.matcher(text).region(from, Math.min(text.length(), from + STATUS_WINDOW));
        int end = next.find() ? next.start() : Math.min(text.length(), from + STATUS_WINDOW);
        Matcher nextMethod = TEST_METHOD.matcher(text).region(from, end);
        if (nextMethod.find()) {
            end = nextMethod.start();
        }
        String window = text.substring(from, end);
        Matcher mvc = MOCKMVC_STATUS.matcher(window);
        if (mvc.find()) {
            if (mvc.group(3) != null) {
                return mvc.group(3);
            }
            String token = mvc.group(2) != null ? mvc.group(2) : mvc.group(1);
            String code = STATUS_NAMES.get(normalize(token));
            if (code != null) {
                return code;
            }
        }
        Matcher rest = REST_STATUS.matcher(window);
        while (rest.find()) {
            if (rest.group(2) != null) {
                return rest.group(2);
            }
            String code = STATUS_NAMES.get(normalize(rest.group(1)));
            if (code != null) {
                return code;
            }
        }
        return null;
    }

    /** {@code isCreated} / {@code CREATED} / {@code HttpStatus.CREATED} → {@code CREATED}。 */
    private static String normalize(String token) {
        if (token == null) {
            return "";
        }
        String upper = token.toUpperCase(Locale.ROOT).replace("_", "");
        return upper.startsWith("IS") && upper.length() > 2 ? upper.substring(2) : upper;
    }

    // ──────────────────────────── 工具 ────────────────────────────

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | java.io.UncheckedIOException e) {
            return null;
        }
    }

    private static String truncate(String line) {
        return line.length() <= MAX_LINE_CHARS ? line : line.substring(0, MAX_LINE_CHARS) + "…";
    }
}
