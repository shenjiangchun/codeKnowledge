package com.huawei.hisi.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 数据导出（2026-12-22，Piora 内核借鉴 G2）：把本实例的数据打包成 zip——SQLite 库、pi 配置目录里的
 * models.json / settings.json / mcp.json（里面只有占位符，不含真实密钥）、技能目录的 SKILL.md。
 * 附一份 SHA-256 清单（manifest.txt，学 Piora 的备份清单），还原前可先校验完整。
 *
 * <p>只做导出：导入/还原涉及停库与原子替换，属运维操作，不在这里做（如实说明）。
 */
@Slf4j
@Component
public class DataExportService {

    private final JdbcTemplate jdbc;
    private final com.huawei.hisi.piagent.PiAgentInstaller installer;

    public DataExportService(JdbcTemplate jdbc, com.huawei.hisi.piagent.PiAgentInstaller installer) {
        this.jdbc = jdbc;
        this.installer = installer;
    }

    /** 打包本实例数据；失败抛异常由控制器兜底。 */
    public byte[] exportZip() {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            StringBuilder manifest = new StringBuilder();
            try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
                String dbPath = databaseFile();
                if (dbPath != null) {
                    add(zip, manifest, "devtool.db", Path.of(dbPath));
                }
                Path agentDir = installer.agentDir();
                if (agentDir != null) {
                    for (String name : List.of("models.json", "settings.json", "mcp.json")) {
                        Path file = agentDir.resolve(name);
                        if (Files.isRegularFile(file)) {
                            add(zip, manifest, "pi-agent/" + name, file);
                        }
                    }
                    Path skills = agentDir.resolve("skills");
                    if (Files.isDirectory(skills)) {
                        try (var stream = Files.walk(skills)) {
                            stream.filter(Files::isRegularFile)
                                    .filter(p -> p.getFileName().toString().equals("SKILL.md"))
                                    .forEach(p -> add(zip, manifest,
                                            "pi-agent/skills/" + skills.relativize(p).toString().replace('\\', '/'), p));
                        }
                    }
                }
                zip.putNextEntry(new ZipEntry("manifest.txt"));
                zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return buffer.toByteArray();
        } catch (Exception e) {
            log.warn("[DataExport] 打包失败: {}", e.getMessage());
            throw new IllegalStateException("数据打包失败：" + e.getMessage());
        }
    }

    private void add(ZipOutputStream zip, StringBuilder manifest, String entryName, Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(bytes);
            zip.closeEntry();
            manifest.append(sha256(bytes)).append("  ").append(entryName).append('\n');
        } catch (IOException e) {
            log.warn("[DataExport] 跳过 {}: {}", entryName, e.getMessage());
        }
    }

    /** SQLite 主库文件的绝对路径（从 SQLite 自己的 database_list 拿，不猜配置）。 */
    String databaseFile() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT file FROM pragma_database_list WHERE name='main'");
            if (rows.isEmpty() || rows.get(0).get("file") == null) {
                return null;
            }
            String file = String.valueOf(rows.get(0).get("file"));
            return file.isBlank() ? null : Path.of(file).toAbsolutePath().toString();
        } catch (Exception e) {
            log.warn("[DataExport] 拿不到主库路径: {}", e.getMessage());
            return null;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            return "sha256-error";
        }
    }
}
