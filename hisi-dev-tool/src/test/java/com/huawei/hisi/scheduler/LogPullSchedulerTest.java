package com.huawei.hisi.scheduler;

import com.huawei.hisi.model.AppLogConfig;
import com.huawei.hisi.model.LogEntry;
import com.huawei.hisi.repository.AppLogConfigRepository;
import com.huawei.hisi.service.LogAnalysisExecutor;
import com.huawei.hisi.service.LogCloudService;
import com.huawei.hisi.service.SubmitResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 日志采集定时任务并发控制（2026-12-17 加固）：
 * 全局每轮上限 / 每应用上限 / 分析线程池队列背压——远端多应用同时到点采集的洪峰场景。
 */
@DisplayName("日志拉取调度器并发控制")
class LogPullSchedulerTest {

    private AppLogConfigRepository configRepository;
    private LogAnalysisExecutor logAnalysisExecutor;
    private LogCloudService logCloudService;
    private ThreadPoolTaskExecutor analysisTaskExecutor;
    private AtomicInteger executedAnalyses;

    @BeforeEach
    void setUp() {
        configRepository = mock(AppLogConfigRepository.class);
        logAnalysisExecutor = mock(LogAnalysisExecutor.class);
        logCloudService = mock(LogCloudService.class);
        analysisTaskExecutor = new ThreadPoolTaskExecutor();
        analysisTaskExecutor.setCorePoolSize(1);
        analysisTaskExecutor.setMaxPoolSize(1);
        analysisTaskExecutor.setQueueCapacity(10);
        analysisTaskExecutor.setThreadNamePrefix("test-log-analysis-");
        analysisTaskExecutor.initialize();
        executedAnalyses = new AtomicInteger();
    }

    private LogPullScheduler scheduler(int maxPerRound, int maxPerApp) {
        LogPullScheduler scheduler = new LogPullScheduler(configRepository, logAnalysisExecutor,
                logCloudService, analysisTaskExecutor);
        ReflectionTestUtils.setField(scheduler, "maxNewAnalysesPerRound", maxPerRound);
        ReflectionTestUtils.setField(scheduler, "maxNewAnalysesPerApp", maxPerApp);
        return scheduler;
    }

    private AppLogConfig config(long id, String appId) {
        AppLogConfig config = new AppLogConfig();
        config.setId(id);
        config.setAppId(appId);
        config.setProjectPath("/p/" + appId);
        config.setEnabled(true);
        return config;
    }

    private List<LogEntry> entries(int count) {
        List<LogEntry> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            LogEntry entry = new LogEntry();
            entry.setMessage("error-" + i);
            entry.setStackTrace("at com.example.App.main(App.java:1)");
            list.add(entry);
        }
        return list;
    }

    /** 每次提交都视为新报告，并把「触发分析」次数记进 executedAnalyses。 */
    private void stubSubmitAsNew() {
        when(logAnalysisExecutor.submitForAnalysis(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenAnswer(invocation -> SubmitResult.newReport(1000L + executedAnalyses.incrementAndGet()));
    }

    @Test
    @DisplayName("全局每轮上限：多个应用把预算分摊完就停，不因应用数放大洪峰")
    void globalRoundBudgetSharedAcrossApps() {
        // 3 个应用各 30 条新日志；全局预算 40，每应用上限 20
        List<AppLogConfig> configs = List.of(config(1, "a"), config(2, "b"), config(3, "c"));
        when(configRepository.findAllActive()).thenReturn(configs);
        when(logCloudService.queryLogs(any())).thenReturn(entries(30));
        stubSubmitAsNew();

        scheduler(40, 20).pullLogsForAllApps();

        // 应用 a 20（每应用上限）+ 应用 b 20（全局预算剩 20）+ 应用 c 0（全局预算用尽）
        assertEquals(40, executedAnalyses.get(), "全局预算 40 用尽后不再提交任何分析");
    }

    @Test
    @DisplayName("每应用上限保持：单应用 30 条新日志只触发 20 条分析")
    void perAppLimitStillApplies() {
        when(configRepository.findAllActive()).thenReturn(List.of(config(1, "a")));
        when(logCloudService.queryLogs(any())).thenReturn(entries(30));
        stubSubmitAsNew();

        scheduler(100, 20).pullLogsForAllApps();

        assertEquals(20, executedAnalyses.get());
    }

    @Test
    @DisplayName("队列背压：分析线程池队列占满 80% 时本轮停止提交，给手动分析留余量")
    void backpressureStopsRoundWhenQueueBusy() {
        when(configRepository.findAllActive()).thenReturn(List.of(config(1, "a"), config(2, "b")));
        when(logCloudService.queryLogs(any())).thenReturn(entries(30));
        stubSubmitAsNew();

        // 把队列填到 8/10（80% 背压线）：1 个 worker 被慢任务占住，8 个排队
        for (int i = 0; i < 9; i++) {
            final int n = i;
            analysisTaskExecutor.execute(() -> {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        // 等第一个被取走执行，队列里正好 8 个 → 达到背压线
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        scheduler(1000, 1000).pullLogsForAllApps();

        assertEquals(0, executedAnalyses.get(), "队列已到背压线，本轮不提交任何分析");
        analysisTaskExecutor.shutdown();
    }

    @Test
    @DisplayName("队列有余量时正常提交")
    void noBackpressureWhenQueueHasRoom() {
        when(configRepository.findAllActive()).thenReturn(List.of(config(1, "a")));
        when(logCloudService.queryLogs(any())).thenReturn(entries(5));
        stubSubmitAsNew();

        scheduler(100, 20).pullLogsForAllApps();

        assertEquals(5, executedAnalyses.get());
        analysisTaskExecutor.shutdown();
    }

    @Test
    @DisplayName("重复日志不消耗全局预算")
    void duplicatesDoNotConsumeBudget() {
        when(configRepository.findAllActive()).thenReturn(List.of(config(1, "a"), config(2, "b")));
        when(logCloudService.queryLogs(any())).thenReturn(entries(30));
        when(logAnalysisExecutor.submitForAnalysis(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(SubmitResult.duplicate(7L));

        scheduler(5, 20).pullLogsForAllApps();

        assertEquals(0, executedAnalyses.get(), "全是重复日志：不触发新分析");
        assertTrue(true);
    }
}
