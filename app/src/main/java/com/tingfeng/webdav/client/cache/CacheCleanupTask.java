package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 缓存清理定时任务。
 * <p>
 * 每 30 秒扫描一次缓存目录，清理超过 2 小时未访问的 .cache 文件。
 * .tmp 临时文件如果存在超过 5 分钟也一并清理（写入进程可能异常退出）。
 * <p>
 * 使用 daemon 线程池，不阻止 JVM 退出。
 */
public class CacheCleanupTask {

    private static final String TAG = "CacheCleanupTask";

    /** 清理间隔：30 秒 */
    private static final long CLEANUP_INTERVAL_SECONDS = 30;
    /** .cache 文件过期时间：2 小时 */
    private static final long CACHE_EXPIRE_MILLIS = TimeUnit.HOURS.toMillis(2);
    /** .tmp 文件过期时间：5 分钟（写入异常残留） */
    private static final long TMP_EXPIRE_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private final String cacheBaseDir;
    private final ScheduledExecutorService scheduler;

    private volatile boolean started;

    /**
     * @param cacheBaseDir 缓存根目录（即 stream_cache 的父目录）
     */
    public CacheCleanupTask(String cacheBaseDir) {
        this.cacheBaseDir = cacheBaseDir;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cache-cleanup");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 启动定时清理任务
     */
    public synchronized void start() {
        if (started) return;
        started = true;
        scheduler.scheduleWithFixedDelay(
                this::cleanup,
                CLEANUP_INTERVAL_SECONDS,
                CLEANUP_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );
        Log.d(TAG, "缓存清理任务已启动，间隔=" + CLEANUP_INTERVAL_SECONDS + "s");
    }

    /**
     * 停止清理任务
     */
    public void stop() {
        scheduler.shutdown();
        started = false;
    }

    /**
     * 执行一次清理扫描
     */
    void cleanup() {
        try {
            File baseDir = new File(cacheBaseDir, "stream_cache");
            if (!baseDir.exists()) return;

            File[] fileDirs = baseDir.listFiles(File::isDirectory);
            if (fileDirs == null) return;

            long now = System.currentTimeMillis();

            for (File dir : fileDirs) {
                cleanupDir(dir, now);
            }
        } catch (Exception e) {
            Log.e(TAG, "清理异常", e);
        }
    }

    /**
     * 清理单个文件缓存目录
     */
    private void cleanupDir(File dir, long now) {
        File[] files = dir.listFiles();
        if (files == null) return;

        for (File file : files) {
            String name = file.getName();
            long age = now - file.lastModified();

            if (name.endsWith(".cache") && age > CACHE_EXPIRE_MILLIS) {
                if (file.delete()) {
                    Log.d(TAG, "清理过期缓存: " + file.getAbsolutePath());
                }
            } else if (name.endsWith(".tmp") && age > TMP_EXPIRE_MILLIS) {
                if (file.delete()) {
                    Log.d(TAG, "清理残留临时文件: " + file.getAbsolutePath());
                }
            }
        }

        // 目录为空时删除目录
        File[] remaining = dir.listFiles();
        if (remaining != null && remaining.length == 0) {
            dir.delete();
        }
    }
}
