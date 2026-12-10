package com.huawei.hisi.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;

/**
 * v6 起后端使用独立的 SQLite 文件（{@code ~/.hisi-devtool/v6/devtool.db}），旧分支仍用
 * {@code ~/.hisi-devtool/devtool.db}：在同一个工作目录里切分支时，两边不会写对方的库。
 *
 * <p>旧分支的库里有账号、项目登记和历史记录。v6 在一台机器上第一次启动时（v6 的目录还不存在）
 * 把旧库复制一份过来，v6 带着原有数据起步；旧文件只读不写，留给旧分支继续用。
 */
final class SqliteLegacyDatabaseAdoption {

    private static final Logger log = LoggerFactory.getLogger(SqliteLegacyDatabaseAdoption.class);

    /** v6 的库文件，相对 {@code ${user.home}}。与 application.yml 的 spring.datasource.url 必须一致。 */
    static final String V6_DB = ".hisi-devtool/v6/devtool.db";

    /** 旧分支的库文件，相对 {@code ${user.home}}。 */
    static final String LEGACY_DB = ".hisi-devtool/devtool.db";

    private SqliteLegacyDatabaseAdoption() {
    }

    /**
     * @param dbPath 本次启动实际使用的库文件
     * @param home   {@code ${user.home}}；单独传参是为了能用临时目录测试
     * @return 本次是否完成了复制
     */
    static boolean adoptOnFirstRun(Path dbPath, Path home) {
        Path target = home.resolve(V6_DB).toAbsolutePath().normalize();
        if (!target.equals(dbPath.toAbsolutePath().normalize())) {
            return false; // 库位置被显式改到了别处，不替调用方做决定
        }
        Path legacy = home.resolve(LEGACY_DB);
        Path v6Dir = target.getParent();
        // 目录已存在就算 v6 跑过：哪怕库文件被删了，也是想从空库开始，不再把旧数据带回来
        if (Files.exists(target) || Files.exists(v6Dir) || !Files.isRegularFile(legacy)) {
            return false;
        }
        try {
            Files.createDirectories(v6Dir);
            copyLegacyDatabase(legacy, v6Dir, target);
        } catch (Exception e) {
            // 只清自己刚建的空目录；目录里已经有东西（例如另一个 v6 实例同时在首次启动）就不动
            deleteIfExists(v6Dir);
            log.warn("[SqliteLegacyDatabaseAdoption] 未能把旧分支的库 {} 带到 {}（{}）。{}",
                    legacy, target, e.toString(),
                    Files.exists(target) ? "v6 目录里已有库文件，按它启动" : "v6 以空库启动");
            return false;
        }
        log.info("[SqliteLegacyDatabaseAdoption] v6 首次启动：已把旧分支的库复制到 {}（{} 字节），旧文件保持不动",
                target, sizeOf(target));
        return true;
    }

    /**
     * 先在 v6 目录里写一个临时文件，再改名为库文件。目标文件已经存在时改名会失败而不会覆盖，
     * 所以无论中途哪一步出错，被清掉的都只会是本次自己写的临时文件。
     * 这里不能带 ATOMIC_MOVE：带了之后“目标已存在”是被覆盖还是报错由实现决定（Windows 上是覆盖）；
     * 不带时同一个目录内本来就是一次改名，目标已存在直接失败。
     */
    static void copyLegacyDatabase(Path legacy, Path v6Dir, Path target) throws Exception {
        Path staged = Files.createTempFile(v6Dir, "devtool.db.", ".copying");
        try {
            SQLiteDataSource source = new SQLiteDataSource();
            source.setUrl("jdbc:sqlite:" + legacy.toAbsolutePath().normalize());
            source.setReadOnly(true);
            try (Connection conn = source.getConnection(); Statement st = conn.createStatement()) {
                // 让 SQLite 自己读出一份一致的快照，比拷文件可靠：旧分支若开着，它已提交的内容也在里面，
                // 而且旧文件从头到尾不会被写
                st.executeUpdate("VACUUM INTO '" + staged.toString().replace("'", "''") + "'");
            }
            Files.move(staged, target);
        } finally {
            deleteIfExists(staged);
        }
    }

    private static void deleteIfExists(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.debug("[SqliteLegacyDatabaseAdoption] 清理 {} 未成功: {}", path, e.toString());
        }
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return -1;
        }
    }
}
