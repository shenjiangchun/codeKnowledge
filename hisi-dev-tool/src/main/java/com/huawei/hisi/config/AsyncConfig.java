package com.huawei.hisi.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.Executor;

/**
 * 异步任务配置
 * 配置日志分析异步线程池
 *
 * 注意: RestTemplate Bean 已移至 ProxyConfig（支持代理热修改）
 */
@Slf4j
@Configuration
@EnableAsync
public class AsyncConfig implements AsyncConfigurer {

    /**
     * 统一调度池（2026-12-29 统一线程池管理）：全部周期任务与一次性调度共用这一个 Spring 托管的池——
     * {@code @Scheduled} 注解任务（Spring 检测到本 bean 后停用自动配置的默认单线程 TaskScheduler）、
     * TokenBucket 令牌补充、仓库刷新调度器的手动触发都走这里。容器统一关闭；worker 死亡由池自动补充。
     * 池大小 4：长任务（如仓库刷新）不饿死短周期任务（令牌补充）。
     */
    @Bean(name = "hisiTaskScheduler")
    public ThreadPoolTaskScheduler hisiTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("hisi-sched-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.initialize();
        return scheduler;
    }

    /**
     * KG 队列消费者线程池（2026-12-29 统一线程池管理）：单线程阻塞消费 LinkedBlockingQueue，
     * 由容器统一关闭（KgGenerationQueue.destroy 里 shutdownNow 打断 take()）。
     */
    @Bean(name = "kgQueueExecutor")
    public ThreadPoolTaskExecutor kgQueueExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("kg-queue-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * 向量生成内部批量池（2026-12-29 统一线程池管理）：并发度来自配置，容器统一关闭，
     * 不再由 VectorGenerationService 自建（远端事故 R1：自建池 + CallerRuns 的 analysis 池
     * 叠出 17 并发线程打爆内存；现在结构/向量在 KG 队列里本就串行）。
     */
    @Bean(name = "vectorGenExecutor")
    public ThreadPoolTaskExecutor vectorGenExecutor(
            @Value("${vector.generation.concurrency:6}") int concurrency,
            @Value("${vector.generation.queue-capacity:0}") int queueCapacity) {
        int pool = Math.max(1, concurrency);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(pool);
        executor.setMaxPoolSize(pool);
        // 2026-12-31 内网缺陷 D5：入口点描述会同时提交一批（默认最多 20 个）future，原来的 pool*2 队列装不下，
        // 默认 AbortPolicy 抛 RejectedExecutionException 让整个向量任务白跑。队列下限放大到能容纳整批；
        // 拒绝策略改 CallerRunsPolicy（提交线程自己执行，形成背压而不打断任务）。
        executor.setQueueCapacity(queueCapacity > 0 ? queueCapacity : Math.max(64, pool * 20));
        executor.setThreadNamePrefix("vector-gen-worker-");
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * 配置异步执行器
     *
     * @return 线程池执行器
     */
    @Override
    @Bean(name = "analysisTaskExecutor")
    public Executor getAsyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        // 核心线程数
        executor.setCorePoolSize(5);

        // 最大线程数
        executor.setMaxPoolSize(10);

        // 队列容量
        executor.setQueueCapacity(100);

        // 线程名称前缀
        executor.setThreadNamePrefix("log-analysis-");

        // 线程空闲时间（秒）
        executor.setKeepAliveSeconds(60);

        // 拒绝策略：调用者运行策略（由调用线程执行任务）
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

        // 等待所有任务完成后关闭线程池
        executor.setWaitForTasksToCompleteOnShutdown(true);

        // 等待任务完成的最长时间（秒）
        executor.setAwaitTerminationSeconds(60);

        // 初始化线程池
        executor.initialize();

        log.info("Async task executor initialized: corePoolSize={}, maxPoolSize={}, queueCapacity={}",
                executor.getCorePoolSize(), executor.getMaxPoolSize(), executor.getQueueCapacity());

        return executor;
    }
}