package com.huawei.hisi.knowledgegraph.codegraph;

import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TypeScript / JavaScript 的字符串常量解析：把前端 ApiClient 的 URI 常量引用算成真实路径。
 *
 * <p>{@code request.get(USER_URL)}、{@code axios.get(API_BASE + '/users')}、模板字面量里的
 * {@code `${API_BASE}/users`}——之前只认字面量，常量引用全漏。本类按源码里的静态写法求值：
 *
 * <ol>
 *   <li>同文件：{@code const X = '…'} / {@code export const X = '…'}（行序取用点之前的最近一次赋值）；</li>
 *   <li>跨文件：{@code import { A, B } from './routes'} / {@code import * as R from '@/routes'} 的相对路径与
 *       {@code @/} 别名（→ src/）解析到目标文件后取其导出的常量；</li>
 *   <li>{@code +} 拼接与模板字面量：能解出的常量替换成值，解不出的标识符记成 {@code ${name}}，
 *       归一化时按路径参数处理。</li>
 * </ol>
 *
 * <p>解不出（运行时变量、函数返回值、npm 包里的常量）就保留原样或标记参数，不猜。
 * 解析器是正则级的（与 {@link FrontendAstParser} 同一取舍：极简、免外部依赖）。
 */
@Slf4j
public class TsConstantResolver {

    /** 同文件常量：export const X = … / const X = …（初始值可以是字面量、拼接或另一个常量引用） */
    private static final Pattern CONST_DECL = Pattern.compile(
            "(?m)^\\s*(?:export\\s+)?const\\s+([A-Za-z_$][\\w$]*)\\s*(?::\\s*[^=]+)?\\s*=\\s*(.+?)\\s*;?\\s*$");
    /** import { A, B } from '…' / import * as R from '…' */
    private static final Pattern IMPORT_NAMED = Pattern.compile(
            "import\\s*\\{\\s*([^}]+)}\\s*from\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern IMPORT_STAR = Pattern.compile(
            "import\\s*\\*\\s*as\\s+([A-Za-z_$][\\w$]*)\\s+from\\s*['\"]([^'\"]+)['\"]");
    /** 标识符（含命名空间点号：R.ORDER_PREFIX） */
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");

    private final Map<String, Map<String, String>> exportsByFile;
    private final Path projectRoot;

    /** 前端项目根目录下的文件索引：相对路径（/ 分隔，无扩展名）→ 实际文件相对路径。 */
    public TsConstantResolver(Path projectRoot, List<String> sourceFiles) {
        this.projectRoot = projectRoot;
        this.exportsByFile = new LinkedHashMap<>();
        Map<String, String> noExtIndex = new LinkedHashMap<>();
        for (String f : sourceFiles) {
            String norm = f.replace('\\', '/');
            String noExt = norm.replaceFirst("\\.[^./]+$", "");
            noExtIndex.putIfAbsent(noExt, norm);
        }
        this.fileIndex = noExtIndex;
    }

    private final Map<String, String> fileIndex;

    /** 同文件里、某行之前的全部常量（行序取最近一次赋值）。 */
    private static Map<String, String> sameFileConstants(String source, int beforeLine) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = CONST_DECL.matcher(source);
        while (m.find()) {
            int line = source.substring(0, m.start()).split("\\R", -1).length;
            if (line > beforeLine) continue;
            out.put(m.group(1), m.group(2));
        }
        return out;
    }

    /** 该文件的导出常量（含 re-export 之外的全部 const）。 */
    private Map<String, String> exportsOf(String file) {
        return exportsByFile.computeIfAbsent(file, f -> {
            Map<String, String> out = new LinkedHashMap<>();
            try {
                if (projectRoot == null) return out;
                Path p = projectRoot.resolve(f);
                if (!Files.isRegularFile(p)) return out;
                String source = Files.readString(p);
                Matcher m = CONST_DECL.matcher(source);
                while (m.find()) out.put(m.group(1), m.group(2));
            } catch (Exception e) {
                log.debug("[TsConstantResolver] 读取 {} 失败: {}", f, e.getMessage());
            }
            return out;
        });
    }

    /** 该文件的 import：名字 → 源文件（相对路径解析 / @/ 别名）。 */
    private Map<String, String> importsOf(String sourceFile, String source) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Matcher m = IMPORT_NAMED.matcher(source); m.find(); ) {
            String specifier = m.group(2);
            String target = resolveModule(specifier, sourceFile);
            for (String name : m.group(1).split(",")) {
                String n = name.trim().replaceAll("\\s+as\\s+.*$", "").trim();
                if (!n.isEmpty()) out.put(n, target);
            }
        }
        for (Matcher m = IMPORT_STAR.matcher(source); m.find(); ) {
            String specifier = m.group(2);
            String target = resolveModule(specifier, sourceFile);
            out.put(m.group(1) + ".", target);
        }
        return out;
    }

    /** 模块说明符 → 项目内相对文件（找不到返回 null）。支持相对路径与 @/ → src/。 */
    private String resolveModule(String specifier, String fromFile) {
        if (!(specifier.startsWith("./") || specifier.startsWith("../") || specifier.startsWith("@/"))) {
            return null;   // npm 包 / 绝对路径：不解析
        }
        String base;
        if (specifier.startsWith("@/")) {
            base = "src/" + specifier.substring(2);
        } else {
            String dir = fromFile.contains("/") ? fromFile.substring(0, fromFile.lastIndexOf('/') + 1) : "";
            base = dir + specifier;
        }
        String norm = base.replaceAll("/+", "/").replaceFirst("^/+", "").replaceAll("(^|/)\\./", "$1");
        // 去掉 ../（简化的相对路径折叠）
        List<String> parts = new ArrayList<>();
        for (String seg : norm.split("/")) {
            if (seg.equals("..")) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
            } else if (!seg.isEmpty() && !seg.equals(".")) {
                parts.add(seg);
            }
        }
        String noExt = String.join("/", parts);
        String direct = fileIndex.get(noExt);
        if (direct != null) return direct;
        // index.ts / index.js
        return fileIndex.get(noExt + "/index");
    }

    /** 把 URL 表达式里的常量标识符替换成值；解不出的标识符记成 ${name}（归一化按路径参数处理）。 */
    public String resolveUrl(String raw, String sourceFile, String source, int line) {
        Map<String, String> local = sameFileConstants(source, line);
        Map<String, String> imported = importsOf(sourceFile, source);
        return resolveTokens(raw, local, imported, new ArrayList<>());
    }

    private String resolveTokens(String text, Map<String, String> local, Map<String, String> imported, List<String> stack) {
        if (text == null || text.isBlank()) return text;
        text = text.trim();
        // 整体是一个带引号的字面量（常量初始值的常见形态）→ 去引号后继续处理
        if (text.length() >= 2 && (text.charAt(0) == '\'' || text.charAt(0) == '"' || text.charAt(0) == '`')
                && text.charAt(text.length() - 1) == text.charAt(0)) {
            text = text.substring(1, text.length() - 1);
        }
        // 模板字面量 ${name}：按常量替换，解不出保持 ${name}
        StringBuffer out = new StringBuffer();
        Matcher tpl = Pattern.compile("\\$\\{([^}]+)}").matcher(text);
        while (tpl.find()) {
            String inner = tpl.group(1).trim();
            String v = lookup(inner, local, imported, stack);
            tpl.appendReplacement(out, Matcher.quoteReplacement(v == null ? tpl.group(0) : v));
        }
        tpl.appendTail(out);
        text = out.toString();

        // 纯标识符：常量 → 值；解不出保持原样
        if (IDENT.matcher(text).matches()) {
            String v = lookup(text, local, imported, stack);
            return v == null ? text : v;
        }
        // + 拼接：逐段解析——引号字面量去引号、已知常量换值、解不出的标识符记成 ${name}（归一化按路径参数处理）
        if (text.contains("+")) {
            StringBuilder sb = new StringBuilder();
            for (String part : text.split("\\+")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                char first = p.charAt(0);
                if ((first == '\'' || first == '"' || first == '`') && p.length() >= 2 && p.charAt(p.length() - 1) == first) {
                    sb.append(p.substring(1, p.length() - 1));
                } else if (IDENT.matcher(p).matches()) {
                    String v = lookup(p, local, imported, stack);
                    sb.append(v == null ? "${" + p + "}" : v);
                } else {
                    sb.append(p);
                }
            }
            return sb.toString();
        }
        return text;
    }

    private String lookup(String name, Map<String, String> local, Map<String, String> imported, List<String> stack) {
        if (stack.contains(name)) return null;
        if (local.containsKey(name)) {
            return resolveInitializer(local.get(name), local, imported, stack, name);
        }
        // import * as R：R.CONST → 目标文件导出的 CONST
        int dot = name.indexOf('.');
        if (dot > 0) {
            String ns = imported.get(name.substring(0, dot) + ".");
            if (ns != null) {
                String v = exportsOf(ns).get(name.substring(dot + 1));
                if (v != null) return resolveInitializer(v, local, imported, stack, name);
            }
        }
        String target = imported.get(name);
        if (target != null) {
            String v = exportsOf(target).get(name);
            if (v != null) return resolveInitializer(v, local, imported, stack, name);
        }
        return null;
    }

    /** 常量初始值本身可能是拼接 / 另一个常量引用：再解一层（带栈防环）。 */
    private String resolveInitializer(String value, Map<String, String> local, Map<String, String> imported,
                                      List<String> stack, String name) {
        if (value == null) return null;
        stack.add(name);
        try {
            return resolveTokens(value, local, imported, stack);
        } finally {
            stack.remove(name);
        }
    }
}
