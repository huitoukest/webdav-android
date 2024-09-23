package com.tingfeng.webdav.client.uil;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.thread.ThreadUtil;

public class AppUtil {
    private static final ThreadPoolExecutor EVENT_POOL = new ThreadPoolExecutor(1, 1, 1, TimeUnit.HOURS, new SynchronousQueue<>(),
            ThreadUtil.newNamedThreadFactory("event-pool", false), new ThreadPoolExecutor.DiscardPolicy(){});

    /**
     * 单线程事件提交
     * 当前一个事件在执行中时,后续事件会被丢弃
     * @param runnable
     */
    public static void execute(Runnable runnable){
        EVENT_POOL.execute(runnable);
    }
}
