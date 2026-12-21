package com.huawei.hisi.neo4j.service;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 语义检索里互不依赖的几路并行跑用的线程池：子查询、分词、结果项的上下文批量查询、前端节点检索。
 * 任务都短、都在等 I/O（向量接口、Neo4j），线程数按核数封顶。
 *
 * <p>池满时由提交任务的那条线程自己跑（CallerRuns）。外层的子查询任务和它内部再拆出来的分词任务共用这一个池：
 * 用排队的话，占满池子的子查询任务会各自等自己排在后面的分词任务，互相等死；提交方自己跑则最坏退化成串行，不会卡住。
 *
 * <p>并行只改「什么时候发出去」，不改「结果怎么合」：每处并行的调用方都按原来的顺序取结果、按原来的逻辑合并，
 * 结果与排序和串行时一致。
 */
public final class SearchChannelPool {

    private static final int SIZE = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));

    private static final ExecutorService POOL = new ThreadPoolExecutor(0, SIZE, 60L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
                Thread thread = new Thread(r, "search-channel");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    private SearchChannelPool() {
    }

    /** 池里有空闲线程就在池里跑，否则在当前线程上跑完再返回（返回的 Future 已完成）。 */
    public static <T> Future<T> submit(Callable<T> task) {
        return POOL.submit(task);
    }
}
