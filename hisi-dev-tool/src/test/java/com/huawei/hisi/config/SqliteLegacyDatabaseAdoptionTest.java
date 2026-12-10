package com.huawei.hisi.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.sqlite.SQLiteDataSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v6 首次启动时把旧分支的 SQLite 库带到 v6 自己的目录。纯文件级测试，不起 Spring 上下文。
 */
class SqliteLegacyDatabaseAdoptionTest {

    private Path home;
    private Path legacy;
    private Path target;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createTempDirectory("hisi-adopt-");
        legacy = home.resolve(SqliteLegacyDatabaseAdoption.LEGACY_DB);
        target = home.resolve(SqliteLegacyDatabaseAdoption.V6_DB);
    }

    @AfterEach
    void tearDown() throws IOException {
        try (Stream<Path> paths = Files.walk(home)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Test
    @DisplayName("首次启动：复制旧库，旧文件一个字节都不变")
    void firstRunCopiesTheOldDatabaseAndLeavesItUntouched() throws Exception {
        createLegacyDatabase(5);
        byte[] before = Files.readAllBytes(legacy);

        assertTrue(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));

        assertEquals(5, count(target), "v6 的库里带着旧数据");
        assertArrayEquals(before, Files.readAllBytes(legacy), "旧分支的库不能被改动");
    }

    @Test
    @DisplayName("第二次启动不再复制，v6 库里之后写的数据保留")
    void aSecondRunDoesNotCopyAgain() throws Exception {
        createLegacyDatabase(5);
        assertTrue(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));
        try (Connection c = open(target, false); Statement st = c.createStatement()) {
            st.executeUpdate("insert into sample(name) values ('written by v6')");
        }
        byte[] afterV6Wrote = Files.readAllBytes(target);

        assertFalse(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));

        assertArrayEquals(afterV6Wrote, Files.readAllBytes(target));
    }

    @Test
    @DisplayName("v6 目录在、库文件被删：是想从空库开始，不把旧数据带回来")
    void av6DirectoryWithoutADatabaseMeansStartEmpty() throws Exception {
        createLegacyDatabase(5);
        Files.createDirectories(target.getParent());

        assertFalse(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));

        assertFalse(Files.exists(target));
    }

    @Test
    @DisplayName("旧分支开着库在写：它已经提交的行也在复制结果里")
    void committedRowsOfARunningOldBranchAreIncluded() throws Exception {
        Files.createDirectories(legacy.getParent());
        try (Connection writer = open(legacy, false); Statement st = writer.createStatement()) {
            st.execute("pragma journal_mode = wal");
            st.executeUpdate("create table sample(id integer primary key, name text)");
            for (int i = 0; i < 3; i++) {
                st.executeUpdate("insert into sample(name) values ('row" + i + "')");
            }
            assertTrue(Files.exists(home.resolve(".hisi-devtool/devtool.db-wal")), "已提交的行还在预写日志里");

            assertTrue(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));
        }

        assertEquals(3, count(target));
        assertEquals(3, count(legacy));
    }

    @Test
    @DisplayName("库位置被改到别处：不替调用方做决定")
    void aDatabaseSomewhereElseIsLeftAlone() throws Exception {
        createLegacyDatabase(5);
        Path elsewhere = home.resolve("somewhere/else/devtool.db");

        assertFalse(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(elsewhere, home));

        assertFalse(Files.exists(elsewhere));
    }

    @Test
    @DisplayName("没有旧库（新机器）：什么都不做，目录也不建")
    void withoutAnOldDatabaseNothingIsCreated() {
        assertFalse(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));

        assertFalse(Files.exists(target.getParent()));
    }

    @Test
    @DisplayName("旧库读不出来：不留半成品，下次启动重试，修好后能带上")
    void anUnreadableOldDatabaseIsReportedAndRetriedNextTime() throws Exception {
        Files.createDirectories(legacy.getParent());
        Files.write(legacy, "this is not a sqlite file at all".getBytes(StandardCharsets.US_ASCII));

        assertFalse(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));
        assertFalse(Files.exists(target));
        assertFalse(Files.exists(target.getParent()), "目录要清掉，否则下次启动会被当成“v6 跑过”");

        Files.delete(legacy);
        createLegacyDatabase(2);
        assertTrue(SqliteLegacyDatabaseAdoption.adoptOnFirstRun(target, home));
        assertEquals(2, count(target));
    }

    @Test
    @DisplayName("目标库文件已经在了：复制这一步失败，原有文件一个字节不动，临时文件清掉")
    void anExistingTargetIsNeverOverwritten() throws Exception {
        createLegacyDatabase(5);
        Files.createDirectories(target.getParent());
        String somebodyElses = "not a database, but it is somebody's file";
        Files.write(target, somebodyElses.getBytes(StandardCharsets.US_ASCII));

        assertThrows(Exception.class,
                () -> SqliteLegacyDatabaseAdoption.copyLegacyDatabase(legacy, target.getParent(), target));

        assertEquals(somebodyElses, Files.readString(target));
        try (Stream<Path> left = Files.list(target.getParent())) {
            assertEquals(1, left.count(), "v6 目录里只应剩原来的那个文件");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("三处写死的位置必须一致：application.yml、DataSourceConfig 的兜底值、这里判断用的常量")
    void configuredLocationsAgreeAcrossYmlAndDataSourceConfig() throws Exception {
        String expected = "jdbc:sqlite:${user.home}/" + SqliteLegacyDatabaseAdoption.V6_DB + "?foreign_keys=on";

        Map<String, Object> yaml;
        try (InputStream in = new ClassPathResource("application.yml").getInputStream()) {
            yaml = new Yaml().load(in);
        }
        Map<String, Object> spring = (Map<String, Object>) yaml.get("spring");

        assertEquals(expected, ((Map<String, Object>) spring.get("datasource")).get("url"));

        // @Value 写的是整段表达式 ${spring.datasource.url:<兜底值>}，比的是兜底值本身
        String prefix = "${spring.datasource.url:";
        String expression = DataSourceConfig.class.getDeclaredField("dbUrl").getAnnotation(Value.class).value();
        assertTrue(expression.startsWith(prefix) && expression.endsWith("}"), expression);
        assertEquals(expected, expression.substring(prefix.length(), expression.length() - 1));
    }

    private void createLegacyDatabase(int rows) throws Exception {
        Files.createDirectories(legacy.getParent());
        try (Connection c = open(legacy, false); Statement st = c.createStatement()) {
            st.executeUpdate("create table sample(id integer primary key, name text)");
            for (int i = 0; i < rows; i++) {
                st.executeUpdate("insert into sample(name) values ('row" + i + "')");
            }
        }
    }

    private static Connection open(Path db, boolean readOnly) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + db);
        ds.setReadOnly(readOnly);
        return ds.getConnection();
    }

    private static int count(Path db) throws Exception {
        try (Connection c = open(db, true); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("select count(*) from sample")) {
            return rs.getInt(1);
        }
    }
}
