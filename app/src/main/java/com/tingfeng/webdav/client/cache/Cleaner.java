package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 缓存清理定时任务（第 3 层缓存机制，替代旧 CacheCleanupTask）。
 * <p>
 * 每 10 秒扫描一次缓存根目录，清理：
 * <ul>
 *   <li>.cache 文件超过 2 小时（mtime）→ 删除，释放空间</li>
 *   <li>.tmp 临时文件超过 5 分钟（写入进程异常退出残留）→ 删除</li>
 *   <li>空目录 → 删除</li>
 * </ul>
 * 活跃播放目录（{@link BlockCache#isActiveDir} 静态注册表）整体跳过：
 * 播放中缓存块即使 mtime 过期也可能正在被播放器读取（FileInputStream 只读不更新 mtime），
 * 清理会破坏 seek 恢复（幽灵索引 → 逐段降级 → 卡死，经验继承 #4）。
 * <p>
 * 全局单例 + 引用计数：BlockCache 通过 {@link #acquire(String)} 获取实例（首次创建并启动），
 * 关闭时通过 {@link #release()} 释放引用；引用计数归零时停止清理任务并置空实例，
 * 避免多实例各自启动常驻清理线程（多实例叠加全目录扫描）。
 * <p>
 * 日志降噪（经验继承 #8）：汇总单行日志（清理 N/跳过 M/释放 X/耗时），仅存在实际清理时输出；
 * 0 清理不打日志，避免 10s 周期下刷屏。
 */
public class Cleaner {

    private static final String TAG = "Cleaner";

    /** 清理间隔：10 秒（用户确认——过期清理更及时，2h 过期阈值不变） */
    private static final long CLEANUP_INTERVAL_SECONDS = 10;
    /** .cache 文件过期时间：2 小时 */
    private static final long CACHE_EXPIRE_MILLIS = TimeUnit.HOURS.toMillis(2);
    /** .tmp 文件过期时间：5 分钟（写入异常残留） */
    private static final long TMP_EXPIRE_MILLIS = TimeUnit.MINUTES.toMillis(5);

    /** 全局唯一实例 */
    private static volatile Cleaner instance;
    /** 单例与引用计数锁 */
    private static final Object LOCK = new Object();
    /** 引用计数：acquire +1 / release -1，归零停止 */
    private static int refCount;

    private final String cacheBaseDir;
    private final ScheduledExecutorService scheduler;

    private volatile boolean started;

    /**
     * @param cacheBaseDir 缓存根目录（stream_cache 的父目录）
     */
    private Cleaner(String cacheBaseDir) {
        this.cacheBaseDir = cacheBaseDir;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cache-cleanup");
            t.setDaemon(true);
            return t;
        });
        start();
    }

    /**
     * 获取全局清理任务实例并增加引用计数。
     * 首次调用创建实例并启动清理；后续调用直接复用已有实例（cacheBaseDir 以首个 acquire 为准）。
     *
     * @param cacheBaseDir 缓存根目录（stream_cache 的父目录）
     */
    public static Cleaner acquire(String cacheBaseDir) {
        synchronized (LOCK) {
            if (instance == null) {
                instance = new Cleaner(cacheBaseDir);
                Log.d(TAG, "缓存清理任务实例创建");
            }
            refCount++;
            return instance;
        }
    }

    /**
     * 释放引用计数；归零时停止清理任务并置空实例。
     * 幂等：引用计数已为 0 时直接返回（钳制，防止重复 release 产生负值）。
     */
    public void release() {
        synchronized (LOCK) {
            if (refCount <= 0) return;
            refCount--;
            if (refCount <= 0) {
                stop();
                instance = null;
                Log.d(TAG, "缓存清理任务已停止（引用计数归零）");
            }
        }
    }

    /** 启动定时清理任务（幂等） */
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

    /** 停止清理任务 */
    public void stop() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        started = false;
    }

    /**
     * 执行一次清理扫描（汇总各目录统计输出单行诊断日志；仅存在实际清理时输出）。
     */
    void cleanup() {
        long start = System.currentTimeMillis();
        CleanupStat total = new CleanupStat();
        try {
            File baseDir = new File(cacheBaseDir, "stream_cache");
            if (!baseDir.exists()) return;

            File[] fileDirs = baseDir.listFiles(File::isDirectory);
            if (fileDirs == null) return;

            long now = System.currentTimeMillis();

            for (File dir : fileDirs) {
                CleanupStat stat = cleanupDir(dir, now);
                if (stat != null) {
                    total.cleaned += stat.cleaned;
                    total.freedBytes += stat.freedBytes;
                    total.skippedDirs += stat.skippedDirs;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "清理异常", e);
        }
        if (total.cleaned > 0) {
            Log.i(TAG, "本轮清理 " + total.cleaned + " 个过期文件, 跳过 "
                    + total.skippedDirs + " 个活跃目录, 释放 " + total.freedBytes
                    + " 字节, 耗时 " + (System.currentTimeMillis() - start) + "ms");
        }
    }

    /**
     * 清理单个文件缓存目录。
     * 活跃播放目录（BlockCache 静态注册表）整体跳过：不执行 listFiles 扫描
     * （10s 周期下避免重复目录遍历），仅统计跳过数。
     *
     * @return 清理统计（目录不可读时返回 null；活跃目录跳过时返回 skippedDirs=1 的统计）
     */
    private CleanupStat cleanupDir(File dir, long now) {
        String dirPath = dir.getAbsolutePath();
        if (BlockCache.isActiveDir(dirPath)) {
            CleanupStat skipStat = new CleanupStat();
            skipStat.skippedDirs = 1;
            return skipStat;
        }

        File[] files = dir.listFiles();
        if (files == null) return null;

        CleanupStat stat = new CleanupStat();
        for (File file : files) {
            String name = file.getName();
            long age = now - file.lastModified();

            if (name.endsWith(".cache") && age > CACHE_EXPIRE_MILLIS) {
                // 释放空间统计必须在 delete 前取 length（删除后 length() 返回 0）
                long size = file.length();
                if (file.delete()) {
                    stat.cleaned++;
                    stat.freedBytes += size;
                }
            } else if (name.endsWith(".tmp") && age > TMP_EXPIRE_MILLIS) {
                long size = file.length();
                if (file.delete()) {
                    stat.cleaned++;
                    stat.freedBytes += size;
                }
            }
        }

        // 目录为空时删除目录
        File[] remaining = dir.listFiles();
        if (remaining != null && remaining.length == 0) {
            dir.delete();
        }
        return stat;
    }

    /** 单目录清理统计（清理块数 + 释放字节数 + 跳过活跃目录数） */
    private static class CleanupStat {
        int cleaned;
        long freedBytes;
        int skippedDirs;
    }
}
