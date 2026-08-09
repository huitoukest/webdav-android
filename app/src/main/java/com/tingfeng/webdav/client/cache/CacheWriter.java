package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import cn.hutool.core.io.FileUtil;

/**
 * 异步缓存写入器（第 3 层缓存机制，替代旧 AsyncCacheWriter）——单线程队列顺序落盘。
 * <p>
 * 写入流程：{blockIndex}.tmp → 原子重命名 → {blockIndex}.cache。rename 原子性保证
 * 清理/读取竞争下不出现半写文件（与 Cleaner 活跃目录跳过双保险）。
 * <p>
 * 三重防重复：① 目标 .cache 文件已存在 → 跳过；② 同一 blockIndex 已在等待队列 → 跳过；
 * ③ 队列满时丢弃最旧任务（DiscardOldest）——未写入的块下次从网络重新获取即可。
 * <p>
 * 写入完成回调（IntConsumer）在 .tmp → .cache 重命名成功后触发，用于 BlockCache
 * 及时更新内存索引（跨会话复用：下次会话构造时磁盘扫描重建索引）。
 */
public class CacheWriter {

    private static final String TAG = "CacheWriter";

    /** 队列容量：单会话高频 seek 下未落盘块上限，超限丢弃最旧（幂等可重取） */
    private static final int QUEUE_CAPACITY = 512;

    /** 优雅关闭等待上限（秒） */
    private static final long SHUTDOWN_WAIT_SECONDS = 5;

    private final String cacheDir;
    private final ExecutorService executor;
    /** 等待写入的块索引集合（去重 + 进度可见） */
    private final Set<Integer> pendingWrites = ConcurrentHashMap.newKeySet();
    private final IntConsumer onWriteCompleted;
    private volatile boolean shutdown;

    /**
     * @param cacheDir         缓存文件存放目录
     * @param onWriteCompleted 写入完成回调（可传 null 表示不通知）
     */
    public CacheWriter(String cacheDir, IntConsumer onWriteCompleted) {
        this.cacheDir = cacheDir;
        this.onWriteCompleted = onWriteCompleted;
        this.executor = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "cache-writer");
                    t.setDaemon(true);
                    return t;
                },
                this::onQueueFull
        );
    }

    /**
     * 队列满时的丢弃策略：等价 DiscardOldest（丢弃最旧、接受最新），
     * 并同步从防重集移除被丢弃块的索引——否则该块索引永久滞留在 pendingWrites，
     * 后续 submit 被误判去重跳过，该块永远无法落盘（防重集必须与队列状态一致）。
     */
    private void onQueueFull(Runnable r, ThreadPoolExecutor e) {
        Runnable oldest = e.getQueue().poll();
        if (oldest instanceof WriteTask) {
            pendingWrites.remove(((WriteTask) oldest).blockIndex);
        }
        e.execute(r);
    }

    /**
     * 提交异步缓存写入任务。
     *
     * @param blockIndex 块索引
     * @param data       块数据
     */
    public void submit(int blockIndex, byte[] data) {
        if (shutdown) {
            Log.w(TAG, "CacheWriter 已关闭，拒绝 block=" + blockIndex);
            return;
        }
        // 防重复①：文件已存在
        File cacheFile = new File(cacheDir, blockIndex + ".cache");
        if (cacheFile.exists()) {
            return;
        }
        // 防重复②：已在队列中
        if (!pendingWrites.add(blockIndex)) {
            return;
        }
        try {
            executor.submit(new WriteTask(blockIndex, data));
        } catch (RejectedExecutionException e) {
            // 提交失败（池已关闭等竞态）→ 回滚防重集，下次可重新提交
            pendingWrites.remove(blockIndex);
            Log.w(TAG, "写入任务提交失败: block=" + blockIndex, e);
        }
    }

    /**
     * 优雅关闭：不再接受新任务，等待当前任务完成（最多 5 秒）。
     */
    public void shutdown() {
        shutdown = true;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public boolean isShutdown() { return shutdown; }

    /** 当前等待中的写入任务数 */
    public int pendingCount() { return pendingWrites.size(); }

    /**
     * 单个写入任务：写 .tmp → 原子重命名 .cache → 完成回调 → 清理防重集。
     */
    private class WriteTask implements Runnable {

        final int blockIndex;
        final byte[] data;

        WriteTask(int blockIndex, byte[] data) {
            this.blockIndex = blockIndex;
            this.data = data;
        }

        @Override
        public void run() {
            try {
                File cacheFile = new File(cacheDir, blockIndex + ".cache");
                // 防重复①的运行时复查：排队期间文件可能已被其他路径写入
                if (cacheFile.exists()) {
                    return;
                }
                File tmpFile = new File(cacheDir, blockIndex + ".tmp");
                FileUtil.mkdir(cacheDir);
                FileUtil.writeBytes(data, tmpFile);
                if (!tmpFile.renameTo(cacheFile)) {
                    Log.e(TAG, "重命名失败: " + tmpFile + " → " + cacheFile);
                    tmpFile.delete();
                    return;
                }
                Log.d(TAG, "缓存块完成: block=" + blockIndex + ", size=" + data.length);
                if (onWriteCompleted != null) {
                    onWriteCompleted.accept(blockIndex);
                }
            } catch (Exception e) {
                Log.e(TAG, "缓存块失败: block=" + blockIndex, e);
                // 清理残留临时文件（防止 .tmp 堆积被 Cleaner 兜底前占用）
                File tmpFile = new File(cacheDir, blockIndex + ".tmp");
                if (tmpFile.exists()) {
                    tmpFile.delete();
                }
            } finally {
                pendingWrites.remove(blockIndex);
            }
        }
    }
}
