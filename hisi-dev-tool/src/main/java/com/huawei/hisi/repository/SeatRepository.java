package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 席位与配额仓储（v7.0 M5.6，team_seat_quota）。限额单行配置；占用 = 活跃账号数（sys_user.status='ACTIVE'）。
 */
@Repository
public class SeatRepository {

    private final JdbcTemplate jdbc;

    public SeatRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 当前限额（默认 100）。 */
    public int getLimit() {
        List<Integer> rows = jdbc.query("SELECT seat_limit FROM team_seat_quota ORDER BY id LIMIT 1",
                (rs, n) -> rs.getInt("seat_limit"));
        return rows.isEmpty() ? 100 : rows.get(0);
    }

    public void setLimit(int limit) {
        int rows = jdbc.update("UPDATE team_seat_quota SET seat_limit = ? WHERE id = 1", limit);
        if (rows == 0) {
            jdbc.update("INSERT INTO team_seat_quota (id, seat_limit) VALUES (1, ?)", limit);
        }
    }

    /** 占用统计：活跃账号数（与实际一致的口径）。 */
    public int usedCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE status = 'ACTIVE'", Integer.class);
        return count == null ? 0 : count;
    }

    public boolean atOrOverLimit() {
        int limit = getLimit();
        return limit > 0 && usedCount() >= limit;
    }
}
