package com.huawei.hisi.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariDataSource;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

@Configuration
public class DataSourceConfig {

    @Value("${app.project_dir:}")
    public static String PROJECT_DIR;

    @Value("${app.project_dir:}")
    public void setProjectDir(String projectDir) {
        PROJECT_DIR = projectDir;
    }

    @Value("${spring.datasource.url:jdbc:sqlite:${user.home}/.hisi-devtool/devtool.db}")
    private String dbUrl;

    @PostConstruct
    public void ensureDirectory() throws IOException {
        // Extract file path from jdbc:sqlite: URL, stripping query params (?foreign_keys=on etc.)
        String path = dbUrl.replace("jdbc:sqlite:", "");
        int qIdx = path.indexOf('?');
        if (qIdx >= 0) path = path.substring(0, qIdx);
        if (!path.startsWith(":")) { // skip :memory:
            Path dbPath = Paths.get(path);
            Files.createDirectories(dbPath.getParent());
        }
    }

    /**
     * v7.0 M1.10：SQLite 连接池 + WAL。
     * - WAL：读写互不阻塞、崩溃恢复更稳（journal_mode 文件级持久，连接级 PRAGMA 一次即可）
     * - busy_timeout=5000：写锁竞争时等待而非立即报 database locked
     * - Hikari 连接池：读并发走池；业务写由 SqliteWriteQueue 串行化（单写者队列）
     */
    @Bean
    public DataSource dataSource() {
        HikariDataSource ds = new HikariDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setJdbcUrl(dbUrl);
        ds.setMaximumPoolSize(10);
        ds.setMinimumIdle(1);
        ds.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA busy_timeout=5000; PRAGMA synchronous=NORMAL");
        ds.setPoolName("hisi-sqlite");
        return ds;
    }

    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
