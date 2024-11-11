package com.tingfeng.webdav.client.uil;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.thread.ThreadUtil;

public class AppUtil {
    private static final ThreadPoolExecutor EVENT_POOL = new ThreadPoolExecutor(1, 1, 1, TimeUnit.HOURS, new SynchronousQueue<>(),
            ThreadUtil.newNamedThreadFactory("event-pool", false), new ThreadPoolExecutor.DiscardPolicy(){});
    private static final ThreadPoolExecutor TASK_POOL = new ThreadPoolExecutor(2, 4, 1, TimeUnit.HOURS, new ArrayBlockingQueue<>(64),
            ThreadUtil.newNamedThreadFactory("task-pool", false), new ThreadPoolExecutor.DiscardPolicy(){});
    /**
     * 单线程事件提交
     * 当前一个事件在执行中时,后续事件会被丢弃
     * @param runnable
     */
    public static void executeInEventPool(Runnable runnable){
        EVENT_POOL.execute(runnable);
    }

    /**
     * 异步任务处理
     * @param runnable
     */
    public static void executeInTaskPool(Runnable runnable){
        TASK_POOL.execute(runnable);
    }
}
