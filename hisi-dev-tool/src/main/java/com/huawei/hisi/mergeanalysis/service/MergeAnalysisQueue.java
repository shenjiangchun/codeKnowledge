package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 合入分析单飞队列（v6.0 T1.5）。
 *
 * <p>同一时刻只执行一个合入分析；后续触发排队并返回位置。完整分析与重跑
 * （rerun-from 端点、驳回重跑）共用这一条队列，没有绕过排队的执行路径。
 * 单消费线程 + {@link LinkedBlockingQueue}：
 * <ul>
 *   <li>入队：记录 {sessionId, 路径/分支, images} 或重跑节点，立即返回排队位置；</li>
 *   <li>位置口径（与建图队列 KgGenerationQueue 一致）：1 = 正在执行；
 *       N ≥ 2 = 等待队列里前面还有 N-1 个（把正在执行的那个算在第 1 位）；</li>
 *   <li>消费：循环 take()，串行调用 {@link MergeAnalysisService}；</li>
 *   <li>单次失败不拖垮队列：service 内部兜底 FAILED，此处继续取下一个；</li>
 *   <li>重启恢复：RUNNING 且零事件的会话（触发后未执行即被中断）重新入队
 *       （多模态 images 不在会话表内，恢复时置空——极端场景下仅丢失图片输入，记入日志）；
 *       最后一条事件是 NODES_CLEARED 的会话 = 重跑已登记未执行，按原节点重新排队；
 *       执行到一半被打断的会话标 FAILED（无法续跑，可重新触发）。</li>
 * </ul>
 */
@Slf4j
@Service
// 启动恢复要查 agent_session 表：全新库上得等建表 initializer 先跑完，否则首启报「no such table」
@DependsOn("SQLiteSchemaInitializer")
public class MergeAnalysisQueue {

    /** 队列元素：执行所需全部入参（触发时快照，与调用方请求解耦）。rerunFromNode 非空 = 从该节点重跑。 */
    public record QueuedRun(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                            List<Map<String, Object>> images, String rerunFromNode) {

        static QueuedRun full(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                              List<Map<String, Object>> images) {
            return new QueuedRun(sessionId, projectPath, sourceBranch, targetBranch, images, null);
        }

        static QueuedRun rerun(long sessionId, String nodeName) {
            return new QueuedRun(sessionId, null, null, null, null, nodeName);
        }

        boolean isRerun() {
            return rerunFromNode != null;
        }
    }

    private static final int RECOVER_SCAN_LIMIT = 500;

    private final MergeAnalysisService mergeAnalysisService;
    private final AgentSessionRepository sessionRepository;
    private final AgentEventRepository eventRepository;

    private final BlockingQueue<QueuedRun> queue = new LinkedBlockingQueue<>();
    /** 当前正在执行的会话（消费线程取到后置位、执行完清空）；排队位置把它算作第 1 位。 */
    private volatile QueuedRun current;
    private final Thread consumer;
    private volatile boolean running = true;

    public MergeAnalysisQueue(MergeAnalysisService mergeAnalysisService,
                              AgentSessionRepository sessionRepository,
                              AgentEventRepository eventRepository) {
        this.mergeAnalysisService = mergeAnalysisService;
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.consumer = new Thread(this::consumeLoop, "merge-analysis-queue");
        this.consumer.setDaemon(true);
    }

    @PostConstruct
    void start() {
        consumer.start();
        recoverPending();
    }

    @PreDestroy
    void stop() {
        running = false;
        consumer.interrupt();
    }

    /** 入队一次完整分析，返回排队位置（1 = 正在执行；N ≥ 2 = 排队中，前面还有 N-1 个）。 */
    public int enqueue(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                       List<Map<String, Object>> images) {
        return offer(QueuedRun.full(sessionId, projectPath, sourceBranch, targetBranch, images));
    }

    /** 入队一次重跑（rerun-from 端点 / 驳回重跑）：与完整分析共用队列，同一时刻只跑一个。 */
    public int enqueueRerun(long sessionId, String nodeName) {
        return offer(QueuedRun.rerun(sessionId, nodeName));
    }

    private int offer(QueuedRun run) {
        queue.add(run);
        Integer position = positionOf(run.sessionId());
        // 刚入队却不在等待队列里 = 已被消费线程取走（即将执行），前面不可能有别人
        return position != null ? position : 1;
    }

    /**
     * 排队位置：1 = 正在执行；N ≥ 2 = 等待队列里前面还有 N-1 个；
     * null = 不在队列（已结束，或从未入队）。
     */
    public Integer positionOf(long sessionId) {
        QueuedRun inFlight = current;
        if (inFlight != null && inFlight.sessionId() == sessionId) {
            return 1;
        }
        int index = 0;
        for (QueuedRun run : queue) {
            index++;
            if (run.sessionId() == sessionId) {
                return index + (inFlight != null ? 1 : 0);
            }
        }
        return null;
    }

    /** 等待队列长度（不含正在执行的那个）。 */
    public int waitingCount() {
        return queue.size();
    }

    public boolean isRunning() {
        return current != null;
    }

    /** 正在执行的会话 id；空闲时 null。 */
    public Long currentSessionId() {
        return current == null ? null : current.sessionId();
    }

    private void consumeLoop() {
        while (running) {
            try {
                QueuedRun run = queue.take();
                current = run;
                try {
                    log.info("[MergeAnalysisQueue] 开始执行 session={}（队列剩余 {}）", run.sessionId(), queue.size());
                    execute(run);
                } catch (Exception e) {
                    // service 已兜底 FAILED；此处只记录，队列继续
                    log.error("[MergeAnalysisQueue] session {} 执行异常，继续下一个", run.sessionId(), e);
                } finally {
                    current = null;
                }
            } catch (InterruptedException e) {
                if (!running) {
                    Thread.currentThread().interrupt();
                    return;
                }
                // 运行中被误中断：吞掉标志继续取下一个（带着标志 take() 会立刻再抛，空转）
            }
        }
    }

    private void execute(QueuedRun run) {
        if (run.isRerun()) {
            mergeAnalysisService.rerunFromNode(run.sessionId(), run.rerunFromNode());
        } else {
            mergeAnalysisService.executeAnalysis(
                    run.sessionId(), run.projectPath(), run.sourceBranch(), run.targetBranch(), run.images());
        }
    }

    /**
     * 重启恢复：RUNNING 且零事件的 MERGE_ANALYSIS 会话 = 触发后未执行即被中断，重新入队；
     * 最后一条事件是 NODES_CLEARED = 重跑已登记但没等到执行，按原节点重新排队；
     * 其余 = 执行到一半被重启打断，无法续跑，标 FAILED 让页面停止等待（可重新触发），不留永远 RUNNING 的僵尸会话。
     */
    void recoverPending() {
        List<AgentSession> sessions = sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.RUNNING.name()), SessionType.MERGE_ANALYSIS.name(), RECOVER_SCAN_LIMIT);
        int recovered = 0;
        int interrupted = 0;
        for (AgentSession session : sessions) {
            if (eventRepository.countBySessionId(session.getId()) == 0) {
                queue.add(QueuedRun.full(session.getId(), session.getProjectPaths(),
                        session.getSourceBranch(), session.getTargetBranch(), null));
                recovered++;
                log.info("[MergeAnalysisQueue] 恢复排队 session={}（images 置空：多模态输入不落会话表）", session.getId());
                continue;
            }
            List<AgentEvent> events = eventRepository.findBySessionId(session.getId());
            AgentEvent last = events.isEmpty() ? null : events.get(events.size() - 1);
            if (last != null && last.getType() == EventType.NODES_CLEARED && session.getRerunFromNode() != null) {
                queue.add(QueuedRun.rerun(session.getId(), session.getRerunFromNode()));
                recovered++;
                log.info("[MergeAnalysisQueue] 恢复排队 session={} 的重跑（from {}）", session.getId(), session.getRerunFromNode());
                continue;
            }
            sessionRepository.updateStatus(session.getId(), SessionStatus.FAILED);
            interrupted++;
            log.warn("[MergeAnalysisQueue] session {} 执行中被重启打断，标记 FAILED", session.getId());
        }
        if (recovered > 0 || interrupted > 0) {
            log.info("[MergeAnalysisQueue] 重启恢复：重新排队 {} 个，标记中断 {} 个", recovered, interrupted);
        }
    }
}
