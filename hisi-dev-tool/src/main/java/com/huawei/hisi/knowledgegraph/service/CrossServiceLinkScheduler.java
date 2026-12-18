package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader;
import com.huawei.hisi.knowledgegraph.link.CrossServiceLinker;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.neo4j.repository.Neo4jServiceNodeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跨服务弱依赖边的生命周期：什么时候重算。
 *
 * <ul>
 *   <li>每天 0 点全局重算（兜底：任何原因丢的边、新接入的项目都能在这一轮补齐）；</li>
 *   <li>某个项目全量/增量构建完成后，重算「它发出去的边」和「指向它的边」（不用等到 0 点）——
 *       后者很关键：调用方先建图、提供方后建图时，只有把调用方一起重算，边才会在建图完成后立刻接上；</li>
 *   <li>手动触发 {@code POST /api/knowledge-graph/cross-service/relink}（全局）。</li>
 * </ul>
 * 每次全局执行落一条 {@code generation_task}（task_type=XSERVICE_LINK）：matched/unresolved 写进 success/fail，
 * 按置信度的分布写进 errorMessage（该列只做展示，不当作错误）。
 * 同一时间只跑一轮（{@link #running} 用 CAS 占位）；全局重算期间到期的局部重连记进 {@link #pending}，全局跑完后补上。
 */
@Service
@Slf4j
public class CrossServiceLinkScheduler {

    public static final String TASK_TYPE = "XSERVICE_LINK";
    public static final String ALL_PROJECTS = "*";

    private final CrossServiceLinker linker;
    private final CrossServiceFactReader factReader;
    private final GenerationTaskRepository taskRepository;
    private final Neo4jServiceNodeRepository serviceNodeRepository;

    /** 总开关：关掉后定时任务与自动重连都不跑，手动触发仍然可用。 */
    @Value("${xservice.link.enabled:true}")
    private boolean enabled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 全局重算进行时错过局部重连的项目 → 用户聚合范围（null=无范围,旧行为）。全局跑完后补。 */
    private final Map<String, List<String>> pending = new java.util.LinkedHashMap<>();

    public CrossServiceLinkScheduler(CrossServiceLinker linker, CrossServiceFactReader factReader,
                                     GenerationTaskRepository taskRepository,
                                     Neo4jServiceNodeRepository serviceNodeRepository) {
        this.linker = linker;
        this.factReader = factReader;
        this.taskRepository = taskRepository;
        this.serviceNodeRepository = serviceNodeRepository;
    }

    /** 每天 0 点：全部已建图项目两两匹配。 */
    @Scheduled(cron = "${xservice.link.cron:0 0 0 * * ?}")
    public void scheduledMidnight() {
        if (!enabled) {
            log.info("[XService] 自动重连已关闭（xservice.link.enabled=false），跳过 0 点任务");
            return;
        }
        relinkAll("schedule");
    }

    /**
     * 某个项目建图/刷新完成后调用：重算它作为调用方的边，以及指向它的调用方的边。
     * 调用方靠服务名（Feign name / URL 主机名）或契约接口全限定名（Dubbo / gRPC / 共享 API）认出来；
     * 两种都对不上的（比如 Feign name 与 spring.application.name 不同名）留给 0 点全局重算。
     */
    public void relinkFor(String projectPath) {
        relinkFor(projectPath, null);
    }

    /**
     * 某个项目建图/刷新完成后调用。
     *
     * <p>{@code userScope} 为空时保持旧行为：重算 [project + 指向它的调用方] 作调用方的边，提供方=全部。
     * 非空时（聚合项目范围）：调用方 = ([project + 指向它的调用方] ∩ userScope)，提供方 = userScope，
     * 匹配只发生在聚合项目内，范围外目标落 UNRESOLVED 占位边。</p>
     */
    public void relinkFor(String projectPath, List<String> userScope) {
        if (!enabled || projectPath == null || projectPath.isBlank()) return;
        // 局部重算同样是先删后写，和别的重算不能并行：占到位就跑，占不到就排队
        if (running.compareAndSet(false, true)) {
            try {
                relinkProjects(projectPath, userScope);
            } catch (Exception e) {
                log.warn("[XService] {} 局部重连失败（不影响构建结果，0 点会补）: {}", projectPath, e.getMessage(), e);
            } finally {
                releaseAndDrain();
            }
        } else {
            enqueue(projectPath, userScope);
        }
    }

    /** 全局重算（手动触发入口也走这里）。 */
    public Map<String, Object> relinkAll(String trigger) {
        return relinkAll(trigger, null);
    }

    /** 全局或范围重算：{@code scope} 非空时两端都限定在聚合项目范围内。 */
    public Map<String, Object> relinkAll(String trigger, List<String> scope) {
        if (!running.compareAndSet(false, true)) {
            return Map.of("status", "RUNNING", "message", "有一轮跨服务重算在进行，请稍后再试");
        }
        GenerationTask task = null;
        try {
            task = taskRepository.insert(GenerationTask.builder()
                    .taskType(TASK_TYPE).projectPath(ALL_PROJECTS).status("RUNNING").progress(0)
                    .startedAt(System.currentTimeMillis() / 1000).createdAt(System.currentTimeMillis() / 1000)
                    .build());
            CrossServiceLinker.Result r = linker.relink(scope, scope);
            int services = 0;
            try {
                services = (int) serviceNodeRepository.count();
            } catch (Exception e) {
                log.warn("[XService] 统计服务数失败（不影响重算）: {}", e.getMessage());
            }
            String detail = "trigger=" + trigger + " services=" + services + " EXACT=" + r.byConfidence().getOrDefault("EXACT", 0)
                    + " INFERRED=" + r.byConfidence().getOrDefault("INFERRED", 0)
                    + " AMBIGUOUS=" + r.byConfidence().getOrDefault("AMBIGUOUS", 0)
                    + " UNRESOLVED=" + r.byConfidence().getOrDefault("UNRESOLVED", 0)
                    + " self=" + r.selfCalls()
                    + " degraded=" + r.degraded() + " deleted=" + r.deleted();
            if (task != null) {
                // 写进去的边都算成功（没对上的也落了占位边，不算任务失败）；分布写进说明列做展示
                int written = r.matched() + r.unresolved();
                taskRepository.updateCompleted(task.getId(), 100, written, written, 0);
                taskRepository.updateErrorMessage(task.getId(), detail);
            }
            log.info("[XService] 全局重连完成: {}", detail);
            return Map.of("status", "DONE", "trigger", trigger, "matched", r.matched(), "unresolved", r.unresolved(),
                    "degraded", r.degraded(), "stale", r.stale(), "deleted", r.deleted(), "byConfidence", r.byConfidence(),
                    "self", r.selfCalls());
        } catch (Exception e) {
            log.error("[XService] 全局重连失败: {}", e.getMessage(), e);
            if (task != null) {
                taskRepository.updateFailed(task.getId(), e.getMessage());
            }
            return Map.of("status", "FAILED", "trigger", trigger, "error", String.valueOf(e.getMessage()));
        } finally {
            releaseAndDrain();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    private void enqueue(String projectPath, List<String> userScope) {
        synchronized (pending) {
            pending.put(projectPath, userScope);
        }
        log.info("[XService] 有一轮重算在进行，{} 的局部重连排到这一轮之后", projectPath);
    }

    /**
     * 这一轮结束：让出占位，再把期间排队的局部重连逐个补做（全局重算可能在这个项目建图完成之前就读完了事实）。
     * 补做的过程中又排进来的，循环结束时再收一次尾。
     */
    private void releaseAndDrain() {
        running.set(false);
        while (true) {
            Map<String, List<String>> todo;
            // 锁只在换队列时持有：补做要查库，不能让并发的 enqueue 卡在锁上
            synchronized (pending) {
                if (pending.isEmpty()) return;
                todo = new java.util.LinkedHashMap<>(pending);
                pending.clear();
            }
            for (Map.Entry<String, List<String>> e : todo.entrySet()) {
                if (!running.compareAndSet(false, true)) {
                    enqueue(e.getKey(), e.getValue());
                    continue;
                }
                try {
                    relinkProjects(e.getKey(), e.getValue());
                } catch (Exception ex) {
                    log.warn("[XService] {} 补做局部重连失败（0 点会补）: {}", e.getKey(), ex.getMessage(), ex);
                } finally {
                    running.set(false);
                }
            }
        }
    }

    /**
     * {@code project} 自己 + 指向它的调用方，作为一组局部重算。
     * {@code userScope} 非空时：调用方 ∩ userScope，提供方 = userScope。
     */
    private void relinkProjects(String project, List<String> userScope) {
        List<String> callers = new java.util.ArrayList<>();
        callers.add(project);
        try {
            factReader.callerProjectsTargeting(project).stream()
                    .filter(p -> !p.equals(project) && !callers.contains(p))
                    .forEach(callers::add);
        } catch (Exception e) {
            log.warn("[XService] 查找指向 {} 的调用方失败，只重算它自己的边: {}", project, e.getMessage());
        }
        boolean scoped = userScope != null && !userScope.isEmpty();
        if (scoped) {
            callers.removeIf(p -> !userScope.contains(p));
        }
        CrossServiceLinker.Result r = linker.relink(callers, scoped ? userScope : null);
        log.info("[XService] 局部重连完成: callers={} providers={} matched={} unresolved={} degraded={}",
                callers, scoped ? userScope : "all", r.matched(), r.unresolved(), r.degraded());
    }
}
