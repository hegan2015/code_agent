package com.codeagent.util;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 显式线程池工厂：统一命名与守护线程属性，禁止业务代码散落使用 Executors 默认工厂。
 */
public final class Threads {

    private Threads() {
    }

    public static ThreadFactory platformFactory(String prefix) {
        return Thread.ofPlatform().daemon().name(prefix + "-", 0).factory();
    }

    public static ThreadFactory virtualFactory(String prefix) {
        return Thread.ofVirtual().name(prefix + "-", 0).factory();
    }

    /** 每任务一个虚拟线程的执行器（无无界队列，线程名带业务前缀）。 */
    public static ExecutorService virtual(String prefix) {
        return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), virtualFactory(prefix), new ThreadPoolExecutor.AbortPolicy());
    }

    /** 固定容量有界线程池，队列满时由调用方执行以形成背压。 */
    public static ExecutorService fixed(String prefix, int threads, int queueCapacity) {
        if (threads < 1 || queueCapacity < 1) {
            throw new IllegalArgumentException("线程数与队列容量必须大于 0");
        }
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), platformFactory(prefix),
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** 定时任务调度器：显式核心线程数、命名守护线程与拒绝策略。 */
    public static ScheduledExecutorService scheduled(String prefix, int coreSize) {
        return scheduled(prefix, coreSize, new ThreadPoolExecutor.AbortPolicy());
    }

    public static ScheduledExecutorService scheduled(String prefix, int coreSize,
                                                     RejectedExecutionHandler rejectedHandler) {
        if (coreSize < 1) {
            throw new IllegalArgumentException("核心线程数必须大于 0");
        }
        return new ScheduledThreadPoolExecutor(coreSize, platformFactory(prefix), rejectedHandler);
    }
}
