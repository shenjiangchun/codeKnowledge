package com.huawei.hisi.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置编码护栏（2026-12-23 真机事故）：主代码里不得用平台默认编码写文件。
 *
 * <p>背景：{@code SettingsController} 两处 {@code new FileWriter(...)} 在 Windows 上按 GBK 落盘
 * application.yml，而启动读取（Spring 的 additional-location 加载）按 UTF-8——下次启动直接
 * {@code MalformedInputException} 挂死（2026-12-22 真机复现，手工 UTF-8 重写才恢复）。
 * {@code FileWriter} / 单参 {@code OutputStreamWriter} 都吃平台默认编码，一律禁止；
 * 写入必须显式 {@code StandardCharsets.UTF_8}。</p>
 */
class NoDefaultEncodingWriterTest {

    private static final Pattern FILE_WRITER = Pattern.compile("new\\s+FileWriter\\s*\\(");
    private static final Pattern OUTPUT_STREAM_WRITER = Pattern.compile("new\\s+OutputStreamWriter\\s*\\(");

    @Test
    @DisplayName("主代码里没有平台默认编码的文件写入（FileWriter / 无显式 Charset 的 OutputStreamWriter）")
    void noDefaultEncodingWritersInMainSources() throws IOException {
        Path root = Paths.get("src", "main", "java");
        assertTrue(Files.isDirectory(root), "应在 hisi-dev-tool 模块目录下运行，找不到 " + root.toAbsolutePath());

        List<String> offenders;
        try (Stream<Path> files = Files.walk(root)) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .flatMap(p -> check(p).stream())
                    .sorted()
                    .toList();
        }
        assertTrue(offenders.isEmpty(),
                "以下文件用平台默认编码写文件（Windows=GBK，会写坏中文配置/日志——一律显式 StandardCharsets.UTF_8）：\n"
                        + String.join("\n", offenders));
    }

    private static List<String> check(Path file) {
        String source;
        try {
            source = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        Matcher fw = FILE_WRITER.matcher(source);
        if (fw.find()) {
            return List.of(file + " -> " + fw.group().trim());
        }
        // OutputStreamWriter：构造调用带嵌套括号时不好用单个正则配对，改为「调用点之后 160 字符内
        // 必须出现显式 Charset 参数」，出现即视为安全（PiProcess 的 UTF-8 调用即此形态）
        Matcher osw = OUTPUT_STREAM_WRITER.matcher(source);
        while (osw.find()) {
            int from = osw.end();
            String tail = source.substring(from, Math.min(source.length(), from + 160));
            if (!tail.contains("Charset")) {
                return List.of(file + " -> new OutputStreamWriter( ...（无显式 Charset，吃平台默认编码）");
            }
        }
        return List.of();
    }
}
