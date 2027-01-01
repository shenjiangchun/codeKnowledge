package com.huawei.hisi.scheduler.service;

import com.huawei.hisi.knowledgegraph.service.BuildMode;
import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.scheduler.model.KgSchedule;
import com.huawei.hisi.scheduler.repository.KgScheduleRepository;
import com.huawei.hisi.service.KnowledgeGraphTaskService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class KgSchedulerService {

    private final KgScheduleRepository repository;
    /** 2026-12-30 统一线程池管理：不再自建 ThreadPoolTaskScheduler，用容器托管的 hisiTaskScheduler。 */
    private final TaskScheduler taskScheduler;
    private final KnowledgeGraphTaskService knowledgeGraphTaskService;
    private final KgGenerationQueue kgGenerationQueue;
    private final Map<Long, ScheduledFuture<?>> activeTasks = new ConcurrentHashMap<>();

    public KgSchedulerService(KgScheduleRepository repository,
                              KnowledgeGraphTaskService knowledgeGraphTaskService,
                              KgGenerationQueue kgGenerationQueue,
                              TaskScheduler taskScheduler) {
        this.repository = repository;
        this.knowledgeGraphTaskService = knowledgeGraphTaskService;
        this.kgGenerationQueue = kgGenerationQueue;
        this.taskScheduler = taskScheduler;
    }

    @PostConstruct
    public void initSchedules() {
        List<KgSchedule> enabled = repository.findEnabled();
        for (KgSchedule schedule : enabled) {
            registerTask(schedule);
        }
        log.info("[KgScheduler] Initialized {} scheduled tasks", enabled.size());
    }

    public void registerTask(KgSchedule schedule) {
        try {
            CronTrigger trigger = new CronTrigger(schedule.getCronExpression());
            ScheduledFuture<?> future = taskScheduler.schedule(() -> executeTask(schedule), trigger);
            activeTasks.put(schedule.getId(), future);
            log.info("[KgScheduler] Registered task {} for project {} with cron {}",
                schedule.getId(), schedule.getProjectPath(), schedule.getCronExpression());
        } catch (Exception e) {
            log.error("[KgScheduler] Failed to register task {}", schedule.getId(), e);
        }
    }

    public void cancelTask(long scheduleId) {
        ScheduledFuture<?> future = activeTasks.remove(scheduleId);
        if (future != null) {
            future.cancel(false);
            log.info("[KgScheduler] Cancelled task {}", scheduleId);
        }
    }

    public void reRegisterTask(KgSchedule schedule) {
        cancelTask(schedule.getId());
        if (schedule.isEnabled()) {
            registerTask(schedule);
        }
    }

    private void executeTask(KgSchedule schedule) {
        log.info("[KgScheduler] Executing {} KG task for {}", schedule.getBuildMode(), schedule.getProjectPath());
        try {
            if (schedule.isGitPullEnabled()) {
                gitPull(schedule);
            }
            BuildMode buildMode = BuildMode.fromString(schedule.getBuildMode());
            if (BuildMode.INCREMENTAL.equals(buildMode)) {
                // 2026-12-30 统一触发入口：kg_schedule 的增量任务也走 KG 队列（与全量共享严格串行队列），
                // 不再在调度线程里直调 incrementalRefresh（那会绕过队列与队列消费者抢 generationSemaphore）
                kgGenerationQueue.enqueueIncremental(schedule.getProjectPath(),
                        schedule.isRefreshDescription(), schedule.isRefreshArchitecture());
            } else {
                // REUSE / WIPE：走全量生成，refreshDescription→generateVector，refreshArchitecture→generateArchitecture
                knowledgeGraphTaskService.startTask(schedule.getProjectPath(), Collections.emptyList(),
                        schedule.isRefreshDescription(), schedule.isRefreshArchitecture(), buildMode);
            }
            long now = System.currentTimeMillis() / 1000;
            repository.updateLastRunAt(schedule.getId(), now);
            log.info("[KgScheduler] Completed {} KG task for {}", schedule.getBuildMode(), schedule.getProjectPath());
        } catch (Exception e) {
            log.error("[KgScheduler] Failed {} KG task for {}", schedule.getBuildMode(), schedule.getProjectPath(), e);
        }
    }

    /** git pull 拉取最新代码（branch 非空用 git pull origin <branch>，否则跟随当前分支）。
     *  限时 5 分钟且持续消费子进程输出：网络卡住时不能永久占用调度线程（线程池只有 2 个），
     *  输出写满管道缓冲时 git 会阻塞在 write 上、永远等不到 exit。 */
    private void gitPull(KgSchedule schedule) {
        File dir = V8Identity.file(schedule.getProjectPath());
        if (!new File(dir, ".git").exists()) {
            log.warn("[KgScheduler] 非 Git 仓库，跳过 git pull: {}", schedule.getProjectPath());
            return;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("pull");
        if (schedule.getBranch() != null && !schedule.getBranch().isBlank()) {
            cmd.add("origin");
            cmd.add(schedule.getBranch());
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(dir);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            // 消费输出，避免管道缓冲满让子进程阻塞
            Thread drain = new Thread(() -> {
                try (var in = p.getInputStream()) {
                    byte[] buf = new byte[8192];
                    while (in.read(buf) >= 0) {
                        // 丢弃即可：内容只是 pull 的进度/统计，成功与否看退出码
                    }
                } catch (Exception ignored) {
                }
            }, "kg-scheduler-git-drain");
            drain.setDaemon(true);
            drain.start();
            boolean exited = p.waitFor(5, TimeUnit.MINUTES);
            if (!exited) {
                p.destroyForcibly();
                log.warn("[KgScheduler] git pull 超时（5 分钟）已强杀: {}", schedule.getProjectPath());
                return;
            }
            if (p.exitValue() == 0) {
                log.info("[KgScheduler] git pull 成功: {}", schedule.getProjectPath());
            } else {
                log.warn("[KgScheduler] git pull 失败（exit={}）: {}", p.exitValue(), schedule.getProjectPath());
            }
        } catch (Exception e) {
            log.warn("[KgScheduler] git pull 异常（跳过，不中断增量）: {}", e.getMessage());
        }
    }
}
