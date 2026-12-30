package com.huawei.hisi.knowledgegraph.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.Value;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PERF-1（2026-12-30）：入口可达方法数的有界 BFS（替代 {@code CALLS*0..50} 全路径枚举）。
 * 注意：Mockito 的 when(...) 里不能再嵌套 stubbing（resultOf 内部有 when）——先把 Result 造好再统一 stub。
 */
@DisplayName("CallChainReachability（有界 BFS 可达计数）")
class CallChainReachabilityTest {

    @Test
    @DisplayName("按层 BFS + visited 去重：重复到达的节点只计一次；语义含入口自身")
    void bfsCountsDistinctReachableIncludingEntries() {
        Session session = mock(Session.class);
        // 第 1 条：入口点方法 id；第 2 条：入口方法存在性；第 3-5 条：depth 0/1/2 的邻居
        Result entries = resultOf("m1");
        Result exists = resultOf("m1");
        Result hop0 = resultOf("m2", "m3");
        Result hop1 = resultOf("m3", "m4");   // m3 重复不应重复计数
        Result hop2 = resultOf();
        when(session.run(anyString(), anyMap())).thenReturn(entries, exists, hop0, hop1, hop2);

        long count = CallChainReachability.countReachableMethods(session, List.of("C:/proj"), 50);
        assertThat(count).isEqualTo(4); // m1, m2, m3, m4
    }

    @Test
    @DisplayName("入口点指向不存在的 Method 节点时不计入（对齐原 MATCH (entry:Method) 语义）")
    void ghostEntryIsNotCounted() {
        Session session = mock(Session.class);
        Result entries = resultOf("ghost");
        Result exists = resultOf();
        when(session.run(anyString(), anyMap())).thenReturn(entries, exists);

        long count = CallChainReachability.countReachableMethods(session, List.of("C:/proj"), 50);
        assertThat(count).isZero();
    }

    @Test
    @DisplayName("无入口点时直接返回 0")
    void noEntryPointsReturnsZero() {
        Session session = mock(Session.class);
        Result empty = resultOf();
        when(session.run(anyString(), anyMap())).thenReturn(empty);
        assertThat(CallChainReachability.countReachableMethods(session, List.of("C:/proj"), 50)).isZero();
    }

    /** 先构造 record 再构造 result，避免在 when(...) 外层调用时出现嵌套 stubbing。 */
    private static Result resultOf(String... ids) {
        Record[] records = new Record[ids.length];
        for (int i = 0; i < ids.length; i++) {
            records[i] = recordOf(ids[i]);
        }
        Result r = mock(Result.class);
        Boolean[] hasNextSeq = new Boolean[ids.length + 1];
        for (int i = 0; i < ids.length; i++) {
            hasNextSeq[i] = true;
        }
        hasNextSeq[ids.length] = false;
        when(r.hasNext()).thenReturn(hasNextSeq[0], Arrays.copyOfRange(hasNextSeq, 1, hasNextSeq.length));
        if (records.length > 0) {
            when(r.next()).thenReturn(records[0], Arrays.copyOfRange(records, 1, records.length));
        }
        return r;
    }

    private static Record recordOf(String id) {
        Record record = mock(Record.class);
        Value value = mock(Value.class);
        when(value.isNull()).thenReturn(false);
        when(value.asString(null)).thenReturn(id);
        when(record.get("id")).thenReturn(value);
        return record;
    }
}
