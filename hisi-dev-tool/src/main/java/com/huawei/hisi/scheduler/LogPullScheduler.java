package com.huawei.hisi.scheduler;

import com.huawei.hisi.model.AppLogConfig;
import com.huawei.hisi.model.LogEntry;
import com.huawei.hisi.model.LogQueryDto;
import com.huawei.hisi.repository.AppLogConfigRepository;
import com.huawei.hisi.service.LogAnalysisExecutor;
import com.huawei.hisi.service.LogCloudService;
import com.huawei.hisi.service.SubmitResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 日志拉取定时任务调度器
 * 每10分钟检查启用的应用配置并拉取错误日志
 *
 * <p>只要 AppLogConfig 表中存在 enabled=true 的记录就会拉取，无需额外配置开关。</p>
 *
 * <p>并发控制（2026-12-17 加固，远端多应用同时到点采集的洪峰场景）：</p>
 * <ul>
 *   <li>单应用每轮上限 {@value #DEFAULT_MAX_PER_APP} 条新分析（削峰：剩余日志下轮窗口重叠期再拉，指纹去重不丢数据）；</li>
 *   <li><b>全局每轮上限</b> {@value #DEFAULT_MAX_PER_ROUND} 条：应用数一多，逐应用上限相乘会在一个轮次里灌出
 *       数百条分析，把分析线程池（5/10/队列 100）打满、把调度线程拖进 CallerRuns 长时间同步执行；</li>
 *   <li><b>容量感知背压</b>：分析线程池队列占用超过 80% 就停止本轮提交——给手动提交的日志分析
 *       （/api/log/analyze 共用同一线程池）留出余量，不让定时采集把交互式分析饿死；</li>
 *   <li>轮次串行：@Scheduled 默认单线程调度器，上一轮没跑完不会重入（fixedRate 错过的 tick 不补）。</li>
 * </ul>
 */
@Slf4j
@Component
public class LogPullScheduler {

    /**
     * 每轮全局最多触发的新分析数（默认 100）。被限流的日志会在下轮窗口重叠期内被再次拉取，
     * 指纹去重保证不丢数据。稳态吞吐 100 条/10min = 600 条/h。
     */
    static final int DEFAULT_MAX_PER_ROUND = 100;

    /** 每轮每应用最多触发的新分析数（默认 20）。 */
    static final int DEFAULT_MAX_PER_APP = 20;

    /** 分析线程池队列占用达到该比例就停止本轮提交（给手动分析留余量）。 */
    private static final double QUEUE_BACKPRESSURE_RATIO = 0.8;

    private final AppLogConfigRepository configRepository;
    private final LogAnalysisExecutor logAnalysisExecutor;
    private final LogCloudService logCloudService;
    private final ThreadPoolTaskExecutor analysisTaskExecutor;

    @Value("${log-pull.max-new-analyses-per-round:" + DEFAULT_MAX_PER_ROUND + "}")
    private int maxNewAnalysesPerRound;

    @Value("${log-pull.max-new-analyses-per-app:" + DEFAULT_MAX_PER_APP + "}")
    private int maxNewAnalysesPerApp;

    public LogPullScheduler(AppLogConfigRepository configRepository,
                            LogAnalysisExecutor logAnalysisExecutor,
                            LogCloudService logCloudService,
                            @Qualifier("analysisTaskExecutor") java.util.concurrent.Executor analysisTaskExecutor) {
        this.configRepository = configRepository;
        this.logAnalysisExecutor = logAnalysisExecutor;
        this.logCloudService = logCloudService;
        // AsyncConfig 的 @Bean 声明类型是 Executor（实例是 ThreadPoolTaskExecutor）：按名字注入再强转拿队列状态
        this.analysisTaskExecutor = (ThreadPoolTaskExecutor) analysisTaskExecutor;
    }

    /**
     * 定时拉取所有启用的应用日志
     * 每10分钟执行一次
     */
    @Scheduled(fixedRate = 600000) // 10 minutes
    public void pullLogsForAllApps() {
        log.info("[LogPullScheduler] 开始定时日志拉取...");

        List<AppLogConfig> configs = configRepository.findAllActive();
        if (configs.isEmpty()) {
            log.debug("[LogPullScheduler] 无启用的配置");
            return;
        }

        int totalLogs = 0;
        int[] budget = {Math.max(1, maxNewAnalysesPerRound)};
        int remainingApps = configs.size();
        for (AppLogConfig config : configs) {
            remainingApps--;
            if (budget[0] <= 0) {
                log.info("[LogPullScheduler] 本轮全局分析预算用尽，剩余 {} 个应用留待下轮", remainingApps);
                break;
            }
            if (queueBackpressured()) {
                log.info("[LogPullScheduler] 分析线程池队列占用已过 {}%，本轮停止提交，剩余 {} 个应用留待下轮（手动分析优先）",
                        Math.round(QUEUE_BACKPRESSURE_RATIO * 100), remainingApps);
                break;
            }
            try {
                int pulledCount = pullLogsForApp(config, budget);
                totalLogs += pulledCount;
                configRepository.updateLastPullAt(config.getAppId());
                log.info("[LogPullScheduler] 应用 {} 拉取完成，入库 {} 条（本轮剩余全局预算 {}）",
                        config.getAppId(), pulledCount, budget[0]);
            } catch (Exception e) {
                log.error("[LogPullScheduler] 应用 {} 日志拉取失败: {}", config.getAppId(), e.getMessage());
            }
        }

        log.info("[LogPullScheduler] 定时拉取完成，共入库 {} 条日志", totalLogs);
    }

    /** 分析线程池队列是否已到背压线：给手动提交留 20% 余量。 */
    private boolean queueBackpressured() {
        try {
            int capacity = analysisTaskExecutor.getQueueCapacity();
            if (capacity <= 0) {
                return false;
            }
            int queued = analysisTaskExecutor.getThreadPoolExecutor().getQueue().size();
            return queued >= (int) (capacity * QUEUE_BACKPRESSURE_RATIO);
        } catch (Exception e) {
            // 拿不到队列状态时不阻断采集（最坏退回旧行为）
            return false;
        }
    }

    /**
     * 为单个应用拉取日志并入库
     *
     * 流程：
     * 1. 构建查询参数（使用配置的 DSL 或默认错误日志查询）
     * 2. 调用 LogCloudService 查询日志
     * 3. 对每条日志调用 submitForAnalysis 入库（带指纹去重）
     *
     * @param config 应用日志配置
     * @param budget 本轮全局剩余预算（就地扣减）
     * @return 入库日志数量
     */
    public int pullLogsForApp(AppLogConfig config, int[] budget) {
        log.debug("[LogPullScheduler] 拉取应用 {} 日志 (dslQuery={})", config.getAppId(), config.getDslQuery());

        // 1. 构建查询参数
        LogQueryDto query = buildQueryFromConfig(config);

        // 2. 查询日志
        List<LogEntry> logs = logCloudService.queryLogs(query);
        log.debug("[LogPullScheduler] 查询到 {} 条日志 (appId={})", logs.size(), config.getAppId());

        // 3. 入库（带指纹去重）
        int storedCount = 0;
        int duplicateCount = 0;
        int newAnalyses = 0;
        int perAppLimit = Math.min(Math.max(1, maxNewAnalysesPerApp), budget[0]);
        for (LogEntry entry : logs) {
            if (entry.getMessage() == null || entry.getMessage().isEmpty()) {
                continue;
            }
            if (budget[0] <= 0) {
                log.info("[LogPullScheduler] 本轮全局分析预算用尽，应用 {} 剩余日志留待下轮", config.getAppId());
                break;
            }

            // 构建查询参数元数据
            Map<String, Object> queryParams = new HashMap<>();
            queryParams.put("appId", config.getAppId());
            queryParams.put("projectPath", config.getProjectPath());
            queryParams.put("dslQuery", config.getDslQuery());
            queryParams.put("pullTime", LocalDateTime.now().toString());
            // Task: Pass projectPackagePrefixes for stack frame identification
            if (config.getProjectPackagePrefixes() != null && !config.getProjectPackagePrefixes().isEmpty()) {
                queryParams.put("projectPackagePrefixes", config.getProjectPackagePrefixes());
            }

            // 调用 submitForAnalysis（带指纹去重），使用 sys_admin 作为 userId 以便前端查询
            // Task 71: Pass configId and appId for grouping reports by scheduled task
            SubmitResult result = logAnalysisExecutor.submitForAnalysis(
                entry.getMessage(),
                entry.getStackTrace() != null ? entry.getStackTrace() : "",
                "sys_admin",
                queryParams,
                config.getId(),
                config.getAppId()
            );

            if (result.reportId() != null) {
                storedCount++;
                // 只有新报告才触发异步分析流水线（避免重复分析）
                if (result.isNew()) {
                    logAnalysisExecutor.executeAnalysis(result.reportId());
                    newAnalyses++;
                    budget[0]--;
                    if (newAnalyses >= perAppLimit) {
                        log.info("[LogPullScheduler] 应用 {} 本轮已触发 {} 条新分析，达到上限，"
                                + "剩余日志留待下轮（查询窗口重叠，指纹去重不丢数据）",
                                config.getAppId(), newAnalyses);
                        break;
                    }
                    if (queueBackpressured()) {
                        log.info("[LogPullScheduler] 分析线程池队列已到背压线，应用 {} 剩余日志留待下轮（手动分析优先）",
                                config.getAppId());
                        break;
                    }
                } else if (result.isDuplicate()) {
                    duplicateCount++;
                    log.debug("[LogPullScheduler] 重复日志跳过分析 (reportId={})", result.reportId());
                }
            }
        }

        if (duplicateCount > 0) {
            log.info("[LogPullScheduler] 应用 {} 检测到 {} 条重复日志，跳过分析", config.getAppId(), duplicateCount);
        }

        return storedCount;
    }

    /**
     * 从配置构建查询参数
     */
    private LogQueryDto buildQueryFromConfig(AppLogConfig config) {
        LogQueryDto query = new LogQueryDto();

        // 使用配置的 DSL 查询
        if (config.getDslQuery() != null && !config.getDslQuery().isEmpty()) {
            query.setDslQuery(config.getDslQuery());
        } else {
            // 默认：查询最近 15 分钟的 ERROR 日志
            query.setErrorOnly(true);
            query.setStartTime(LocalDateTime.now().minusMinutes(15));
            query.setEndTime(LocalDateTime.now());
            query.setSize(100);
        }

        return query;
    }
}
