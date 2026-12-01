package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader;
import com.huawei.hisi.knowledgegraph.link.FrontendBackendLinker;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 前端 → 后端 跨层弱依赖边的生命周期（与 {@link CrossServiceLinkScheduler} 同一套口径）：
 *
 * <ul>
 *   <li>每天 0 点全局重算（与跨服务重算同一个 cron / 同一个开关）；</li>
 *   <li>前端项目建图完成后，重算它的边；后端项目建图完成后，后端入口变了，重算全部前端的边；</li>
 *   <li>手动触发 {@code POST /api/knowledge-graph/frontend-backend/relink}（全局）。</li>
 * </ul>
 * 全局执行落 {@code generation_task}（task_type=FRONTEND_BACKEND_LINK），按置信度分布写说明列。
 */
@Service
@Slf4j
public class FrontendBackendLinkScheduler {

    public static final String TASK_TYPE = "FRONTEND_BACKEND_LINK";
    public static final String ALL_PROJECTS = "*";

    private final FrontendBackendLinker linker;
    private final FrontendBackendFactReader factReader;
    private final GenerationTaskRepository taskRepository;

    @Value("${xservice.link.enabled:true}")
    private boolean enabled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, List<String>> pending = new java.util.LinkedHashMap<>();

    public FrontendBackendLinkScheduler(FrontendBackendLinker linker, FrontendBackendFactReader factReader,
                                        GenerationTaskRepository taskRepository) {
        this.linker = linker;
        this.factReader = factReader;
        this.taskRepository = taskRepository;
    }

    /** 每天 0 点：全部前端 × 全部后端重算（与跨服务重算同 cron）。 */
    @Scheduled(cron = "${xservice.link.cron:0 0 0 * * ?}")
    public void scheduledMidnight() {
        if (!enabled) {
            log.info("[FbLink] 自动重连已关闭（xservice.link.enabled=false），跳过 0 点任务");
            return;
        }
        relinkAll("schedule");
    }

    /**
     * 项目建图完成后调用：前端项目 → 重算它自己的边；后端项目 → 后端入口变了，重算全部前端。
     */
    public void relinkFor(String projectPath) {
        relinkFor(projectPath, null);
    }

    /**
     * 项目建图完成后调用。
     *
     * <p>{@code userScope} 为空时保持旧行为：前端项目 → 重算它自己的边（后端入口=全部）；
     * 后端项目 → 重算全部前端。非空时（聚合项目范围）：前端调用方与后端入口都限定在
     * userScope 内，范围外目标落 UNRESOLVED 占位边。</p>
     */
    public void relinkFor(String projectPath, List<String> userScope) {
        if (!enabled || projectPath == null || projectPath.isBlank()) return;
        if (!running.compareAndSet(false, true)) {
            synchronized (pending) {
                pending.put(projectPath, userScope);
            }
            log.info("[FbLink] 有一轮重算在进行，{} 排到这一轮之后", projectPath);
            return;
        }
        try {
            relinkScope(projectPath, userScope);
        } catch (Exception e) {
            log.warn("[FbLink] {} 局部重连失败（不影响构建，0 点会补）: {}", projectPath, e.getMessage(), e);
        } finally {
            releaseAndDrain();
        }
    }

    /** 全局重算（手动触发入口也走这里）。 */
    public Map<String, Object> relinkAll(String trigger) {
        return relinkAll(trigger, null);
    }

    /** 全局或范围重算：{@code scope} 非空时前端调用方与后端入口都限定在聚合项目范围内。 */
    public Map<String, Object> relinkAll(String trigger, List<String> scope) {
        if (!running.compareAndSet(false, true)) {
            return Map.of("status", "RUNNING", "message", "有一轮前后端跨层重算在进行，请稍后再试");
        }
        GenerationTask task = null;
        try {
            task = taskRepository.insert(GenerationTask.builder()
                    .taskType(TASK_TYPE).projectPath(ALL_PROJECTS).status("RUNNING").progress(0)
                    .startedAt(System.currentTimeMillis() / 1000).createdAt(System.currentTimeMillis() / 1000)
                    .build());
            FrontendBackendLinker.Result r = linker.relink(scope, scope);
            String detail = "trigger=" + trigger + " EXACT=" + r.byConfidence().getOrDefault("EXACT", 0)
                    + " INFERRED=" + r.byConfidence().getOrDefault("INFERRED", 0)
                    + " AMBIGUOUS=" + r.byConfidence().getOrDefault("AMBIGUOUS", 0)
                    + " UNRESOLVED=" + r.byConfidence().getOrDefault("UNRESOLVED", 0)
                    + " deleted=" + r.deleted();
            if (task != null) {
                int written = r.matched() + r.unresolved();
                taskRepository.updateCompleted(task.getId(), 100, written, written, 0);
                taskRepository.updateErrorMessage(task.getId(), detail);
            }
            log.info("[FbLink] 全局重连完成: {}", detail);
            return Map.of("status", "DONE", "trigger", trigger, "matched", r.matched(), "unresolved", r.unresolved(),
                    "degraded", r.degraded(), "stale", r.stale(), "deleted", r.deleted(), "byConfidence", r.byConfidence());
        } catch (Exception e) {
            log.error("[FbLink] 全局重连失败: {}", e.getMessage(), e);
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

    /**
     * 前端项目 → 重算它自己；后端项目 → 重算全部前端（入口变了）。判定：有 ApiClient 节点的是前端。
     * {@code userScope} 非空时调用方与后端入口都限定在 userScope 内。
     */
    private void relinkScope(String projectPath, List<String> userScope) {
        boolean scoped = userScope != null && !userScope.isEmpty();
        List<String> frontends = factReader.frontendProjectPaths();
        if (frontends.contains(projectPath)) {
            List<String> clients = scoped ? userScope : List.of(projectPath);
            FrontendBackendLinker.Result r = linker.relink(clients, scoped ? userScope : null);
            log.info("[FbLink] 局部重连完成: frontend={} providers={} matched={} unresolved={}",
                    projectPath, scoped ? userScope : "all", r.matched(), r.unresolved());
        } else {
            FrontendBackendLinker.Result r = linker.relink(scoped ? userScope : null, scoped ? userScope : null);
            log.info("[FbLink] 后端 {} 入口变化，{} 重连: matched={} unresolved={}",
                    projectPath, scoped ? "范围=" + userScope : "全部前端", r.matched(), r.unresolved());
        }
    }

    private void releaseAndDrain() {
        running.set(false);
        while (true) {
            Map<String, List<String>> todo;
            synchronized (pending) {
                if (pending.isEmpty()) return;
                todo = new java.util.LinkedHashMap<>(pending);
                pending.clear();
            }
            for (Map.Entry<String, List<String>> e : todo.entrySet()) {
                if (!running.compareAndSet(false, true)) {
                    synchronized (pending) {
                        pending.put(e.getKey(), e.getValue());
                    }
                    continue;
                }
                try {
                    relinkScope(e.getKey(), e.getValue());
                } catch (Exception ex) {
                    log.warn("[FbLink] {} 补做局部重连失败（0 点会补）: {}", e.getKey(), ex.getMessage(), ex);
                } finally {
                    running.set(false);
                }
            }
        }
    }
}
