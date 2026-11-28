package com.huawei.hisi.ram.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase2 精准定位的进度登记（原在 {@code RamPhase2V2Controller} 的内存表）。
 *
 * <p>挪成独立组件让「运行托盘」聚合接口能读到进度；仍是进程内存，
 * 后端重启即丢（会话本身会恢复成可续状态，进度从 0 重算）。
 */
@Component
public class Phase2ProgressRegistry {

    public record Progress(int chainsTotal, int chainsCompleted, String currentChain) {}

    private final Map<Long, Progress> bySession = new ConcurrentHashMap<>();

    public void put(long sessionId, Progress progress) {
        bySession.put(sessionId, progress);
    }

    public Progress get(long sessionId) {
        return bySession.get(sessionId);
    }
}
