package com.huawei.hisi.knowledgegraph.service;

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

/**
 * 跨服务弱依赖边的生命周期：什么时候重算。
 *
 * <ul>
 *   <li>每天 0 点全局重算（兜底：任何原因丢的边、新接入的项目都能在这一轮补齐）；</li>
 *   <li>某个项目全量/增量构建完成后，对它作为调用方的边局部重算（不用等到 0 点）；</li>
 *   <li>手动触发 {@code POST /api/knowledge-graph/cross-service/relink}（全局）。</li>
 * </ul>
 * 每次执行落一条 {@code generation_task}（task_type=XSERVICE_LINK）：matched/unresolved 写进 success/fail，
 * 按置信度的分布写进 errorMessage（该列只做展示，不当作错误）。并发用 {@code running} 标志挡住：同一时间只跑一轮。
 */
@Service
@Slf4j
public class CrossServiceLinkScheduler {

    public static final String TASK_TYPE = "XSERVICE_LINK";
    public static final String ALL_PROJECTS = "*";

    private final CrossServiceLinker linker;
    private final GenerationTaskRepository taskRepository;
    private final Neo4jServiceNodeRepository serviceNodeRepository;

    /** 总开关：关掉后定时任务与自动重连都不跑，手动触发仍然可用。 */
    @Value("${xservice.link.enabled:true}")
    private boolean enabled;

    private volatile boolean running = false;

    public CrossServiceLinkScheduler(CrossServiceLinker linker, GenerationTaskRepository taskRepository,
                                     Neo4jServiceNodeRepository serviceNodeRepository) {
        this.linker = linker;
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

    /** 某个项目建图/刷新完成后调用：只重算它作为调用方的边，以及别的项目指向它的边。 */
    public void relinkFor(String projectPath) {
        if (!enabled || projectPath == null || projectPath.isBlank()) return;
        if (running) {
            log.info("[XService] 有一轮重算在进行，{} 的局部重连留给下一轮 0 点任务", projectPath);
            return;
        }
        try {
            // 该项目作为调用方的边：局部重算；指向它的边：该项目的入口变了，别的项目对它的匹配可能变了，
            // 但那需要全局重算才能发现——留给 0 点。这里的局部重算保证「它发出去的调用」是最新的。
            CrossServiceLinker.Result r = linker.relink(List.of(projectPath));
            log.info("[XService] {} 局部重连完成: matched={} unresolved={}", projectPath, r.matched(), r.unresolved());
        } catch (Exception e) {
            log.warn("[XService] {} 局部重连失败（不影响构建结果，0 点会补）: {}", projectPath, e.getMessage(), e);
        }
    }

    /** 全局重算（手动触发入口也走这里）。 */
    public Map<String, Object> relinkAll(String trigger) {
        if (running) {
            return Map.of("status", "RUNNING", "message", "有一轮跨服务重算在进行，请稍后再试");
        }
        running = true;
        GenerationTask task = null;
        try {
            task = taskRepository.insert(GenerationTask.builder()
                    .taskType(TASK_TYPE).projectPath(ALL_PROJECTS).status("RUNNING").progress(0)
                    .startedAt(System.currentTimeMillis() / 1000).createdAt(System.currentTimeMillis() / 1000)
                    .build());
            CrossServiceLinker.Result r = linker.relink(null);
            int services = (int) serviceNodeRepository.count();
            String detail = "trigger=" + trigger + " services=" + services + " EXACT=" + r.byConfidence().getOrDefault("EXACT", 0)
                    + " INFERRED=" + r.byConfidence().getOrDefault("INFERRED", 0)
                    + " AMBIGUOUS=" + r.byConfidence().getOrDefault("AMBIGUOUS", 0)
                    + " UNRESOLVED=" + r.byConfidence().getOrDefault("UNRESOLVED", 0)
                    + " deleted=" + r.deleted();
            if (task != null) {
                taskRepository.updateCompleted(task.getId(), 100, r.matched() + r.unresolved(), r.matched(), r.unresolved());
                task.setErrorMessage(detail);
                taskRepository.save(task);
            }
            log.info("[XService] 全局重连完成: {}", detail);
            return Map.of("status", "DONE", "trigger", trigger, "matched", r.matched(), "unresolved", r.unresolved(),
                    "deleted", r.deleted(), "byConfidence", r.byConfidence());
        } catch (Exception e) {
            log.error("[XService] 全局重连失败: {}", e.getMessage(), e);
            if (task != null) {
                taskRepository.updateFailed(task.getId(), e.getMessage());
            }
            return Map.of("status", "FAILED", "trigger", trigger, "error", String.valueOf(e.getMessage()));
        } finally {
            running = false;
        }
    }

    public boolean isRunning() {
        return running;
    }
}
