package com.tingfeng.webdav.client.uil;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.thread.ThreadUtil;

public class AppUtil {
    private static final ThreadPoolExecutor EVENT_POOL = new ThreadPoolExecutor(1, 1, 1, TimeUnit.HOURS, new SynchronousQueue<>(),
            ThreadUtil.newNamedThreadFactory("event-pool", false), new ThreadPoolExecutor.DiscardPolicy(){});
    /**
     * 列表操作单线程池：list/refresh/setCurrentPath/verifyLogin
     * 保护 WebdavClientContext 路径状态机；有界队列 + 丢弃最旧，快速连续操作保留最新
     */
    private static final ThreadPoolExecutor LIST_POOL = new ThreadPoolExecutor(1, 1, 1, TimeUnit.HOURS, new LinkedBlockingQueue<>(16),
            ThreadUtil.newNamedThreadFactory("list-pool", false), new ThreadPoolExecutor.DiscardOldestPolicy(){});
    /**
     * 播放/投屏单线程池：showPlay 准备/pushToDevice/closePlay/refreshDevices
     * 保护 simpleServer/DLNA 状态；有界队列 + 丢弃最旧
     */
    private static final ThreadPoolExecutor PLAY_POOL = new ThreadPoolExecutor(1, 1, 1, TimeUnit.HOURS, new LinkedBlockingQueue<>(16),
            ThreadUtil.newNamedThreadFactory("play-pool", false), new ThreadPoolExecutor.DiscardOldestPolicy(){});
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
     * 列表操作串行提交（单线程 FIFO，先进先出）
     * @param runnable
     */
    public static void executeInListPool(Runnable runnable){
        LIST_POOL.execute(runnable);
    }

    /**
     * 播放/投屏操作串行提交（单线程 FIFO，先进先出）
     * @param runnable
     */
    public static void executeInPlayPool(Runnable runnable){
        PLAY_POOL.execute(runnable);
    }

    /**
     * 异步任务处理
     * @param runnable
     */
    public static void executeInTaskPool(Runnable runnable){
        TASK_POOL.execute(runnable);
    }
}
