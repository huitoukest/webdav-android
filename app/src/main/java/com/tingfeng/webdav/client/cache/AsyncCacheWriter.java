package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.io.FileUtil;

/**
 * 异步缓存写入器。
 * <p>
 * 单线程（队列512）顺序写入，保证同一块不会被重复提交。
 * 写入流程：{blockIndex}.tmp → 原子重命名 → {blockIndex}.cache
 * <p>
 * 三重防重复保障：
 * 1. CombinedInputStream 构建 segment 时已排除已缓存块
 * 2. submit() 写入前检查目标 .cache 文件是否存在
 * 3. pendingWrites 去重集合同一块不会重复入队
 * <p>
 * 写入完成回调：通过 {@link CacheWriteListener} 在 .tmp → .cache 重命名成功后通知调用方，
 * 用于上层（如 StreamCacheProxy）及时更新内存索引，避免重复读取刚写入的块。
 */

/**
 * 缓存写入完成回调。
 * 当 .tmp → .cache 重命名成功后触发，用于通知 StreamCacheProxy 更新内存索引。
 */
@FunctionalInterface
public interface CacheWriteListener {
    void onCacheWriteCompleted(int blockIndex);
}

public class AsyncCacheWriter {

    private static final String TAG = "AsyncCacheWriter";

    private final String cacheDir;
    private final ExecutorService executor;
    private final Set<Integer> pendingWrites = ConcurrentHashMap.newKeySet();
    private volatile boolean shutdown;
    private final CacheWriteListener listener;

    /**
     * @param cacheDir 缓存文件存放目录
     * @param listener 写入完成回调（可选，传 null 表示不需要通知）
     */
    public AsyncCacheWriter(String cacheDir, CacheWriteListener listener) {
        this.cacheDir = cacheDir;
        this.listener = listener;
        this.executor = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(512),
                r -> {
                    Thread t = new Thread(r, "cache-writer");
                    t.setDaemon(true);
                    return t;
                },
                // 队列满时静默丢弃最旧任务（未写入的块下次从网络重新获取即可）
                new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    /**
     * 提交异步缓存写入任务。
     * <p>
     * 三重防重复：
     * ① 目标 .cache 文件已存在 → 跳过
     * ② 同一 blockIndex 已在等待队列中 → 跳过
     * ③ executor 内部 DiscardOldestPolicy 防堆积
     *
     * @param blockIndex 块索引
     * @param data       块数据
     */
    public void submit(int blockIndex, byte[] data) {
        if (shutdown) {
            Log.w(TAG, "AsyncCacheWriter 已关闭，拒绝 block=" + blockIndex);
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

        executor.submit(() -> {
            try {
                File tmpFile = new File(cacheDir, blockIndex + ".tmp");
                // 确保目录存在
                FileUtil.mkdir(cacheDir);
                FileUtil.writeBytes(data, tmpFile);
                if (!tmpFile.renameTo(cacheFile)) {
                    Log.e(TAG, "重命名失败: " + tmpFile + " → " + cacheFile);
                    tmpFile.delete();
                } else {
                    Log.d(TAG, "缓存块完成: block=" + blockIndex + ", size=" + data.length);
                    if (listener != null) {
                        listener.onCacheWriteCompleted(blockIndex);
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "缓存块失败: block=" + blockIndex, e);
                // 清理残留临时文件
                File tmpFile = new File(cacheDir, blockIndex + ".tmp");
                if (tmpFile.exists()) tmpFile.delete();
            } finally {
                pendingWrites.remove(blockIndex);
            }
        });
    }

    /**
     * 优雅关闭：不再接受新任务，等待当前任务完成（最多等5秒）
     */
    public void shutdown() {
        shutdown = true;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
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
}
