package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.hutool.core.io.FileUtil;

/**
 * 1MB 块缓存管理器（per-block 文件存储）
 *
 * 每个块独立文件存储于 {cacheDir}/{blockNumber}，文件存在 = 已缓存。
 * 写操作使用临时文件 + rename 原子重命名保证一致性。
 * 不需要索引文件，不需要锁，不需要状态机。
 */
public class BlockCacheManager {

    private static final String TAG = "BlockCacheManager";

    public static final long BLOCK_SIZE = 1 * 1024 * 1024L;

    private final String cacheDir;
    private final long totalLength;
    private final int blockCount;
    private final BlockWriteBehind writeBehind;

    /**
     * 创建 per-block 缓存管理器
     *
     * @param cacheDir    块文件存储目录，每个块存为 {cacheDir}/{blockNumber}
     * @param totalLength 文件总大小（字节）
     */
    public BlockCacheManager(String cacheDir, long totalLength) {
        this.cacheDir = cacheDir;
        this.totalLength = totalLength;
        this.blockCount = (int) ((totalLength + BLOCK_SIZE - 1) / BLOCK_SIZE);
        this.writeBehind = new BlockWriteBehind();
    }

    /**
     * 获取块文件的 File 对象
     */
    private File getBlockFile(int blockIndex) {
        return new File(cacheDir, String.valueOf(blockIndex));
    }

    /**
     * 根据字节偏移量计算块索引
     */
    public int getBlockIndex(long offset) {
        return (int) (offset / BLOCK_SIZE);
    }

    /**
     * 获取块在文件中的起始偏移
     */
    public long getBlockStart(int blockIndex) {
        return blockIndex * BLOCK_SIZE;
    }

    /**
     * 获取块的实际大小（最后一块可能 < BLOCK_SIZE）
     */
    public long getBlockSize(int blockIndex) {
        if (blockIndex < blockCount - 1) {
            return BLOCK_SIZE;
        }
        long lastBlockSize = totalLength - getBlockStart(blockIndex);
        return lastBlockSize > 0 ? lastBlockSize : 0;
    }

    /**
     * 获取总块数
     */
    public int getBlockCount() {
        return blockCount;
    }

    /**
     * 获取文件总大小
     */
    public long getTotalLength() {
        return totalLength;
    }

    /**
     * 获取缓存文件目录
     */
    public String getCacheDir() {
        return cacheDir;
    }

    /**
     * 获取异步写缓存管理器
     */
    public BlockWriteBehind getWriteBehind() {
        return writeBehind;
    }

    /**
     * 检查块是否完全可用（文件存在且大小有效）
     *
     * @param blockIndex 块索引
     * @return true 表示块数据已缓存且可读
     */
    public boolean isFullyAvailable(int blockIndex) {
        File blockFile = getBlockFile(blockIndex);
        if (!blockFile.exists()) {
            return false;
        }
        // 非末块大小异常视为不可用
        if (blockIndex < blockCount - 1 && blockFile.length() != BLOCK_SIZE) {
            return false;
        }
        return true;
    }

    /**
     * 读取指定块的完整数据
     *
     * 从 {cacheDir}/{blockNumber} 文件中读取。
     * 非末块 < BLOCK_SIZE 视为文件损坏，删除后返回 null（上层降级走 WebDAV）。
     *
     * @param blockIndex 块索引
     * @return 完整的块数据，数据不可用时返回 null（调用方应降级处理）
     */
    public byte[] readBlock(int blockIndex) {
        File blockFile = getBlockFile(blockIndex);
        if (!blockFile.exists()) {
            return null;
        }
        try {
            byte[] data = FileUtil.readBytes(blockFile);
            // 非末块 < BLOCK_SIZE → 文件损坏
            if (data.length < BLOCK_SIZE && blockIndex < blockCount - 1) {
                Log.w(TAG, "非末块 " + blockIndex + " 大小异常: " + data.length + " < " + BLOCK_SIZE + "，标记损坏并删除");
                blockFile.delete();
                return null;
            }
            return data;
        } catch (Exception e) {
            Log.w(TAG, "readBlock 读取失败: blockIndex=" + blockIndex, e);
            return null;
        }
    }

    /**
     * 保存块数据到 per-block 文件
     *
     * 写操作使用临时文件 + rename 原子重命名保证写入一致性：
     * 1. 写入临时文件 {cacheDir}/.tmp_{blockIndex}_{timestamp}
     * 2. rename 为最终文件 {cacheDir}/{blockIndex}
     * 写入失败时自动清理临时文件，不阻塞读取。
     *
     * @param blockIndex 块索引
     * @param data       块数据
     * @throws IOException 写入失败
     */
    public void saveBlock(int blockIndex, byte[] data) throws IOException {
        File targetFile = getBlockFile(blockIndex);
        File tmpFile = new File(cacheDir, ".tmp_" + blockIndex + "_" + System.nanoTime());
        try {
            FileUtil.writeBytes(data, tmpFile);
            if (!tmpFile.renameTo(targetFile)) {
                throw new IOException("重命名临时文件失败: " + tmpFile + " → " + targetFile);
            }
        } catch (Exception e) {
            if (tmpFile.exists()) {
                tmpFile.delete();
            }
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("保存块数据失败: blockIndex=" + blockIndex, e);
        }
    }

    // ========================================================================
    // BlockWriteBehind — 写缓存异步化
    // ========================================================================

    /**
     * 异步写缓存管理器。
     *
     * 使用单线程顺序执行写任务，避免并发写冲突。
     * 通过 pendingWrites Set 去重，防止同一块被重复提交写入。
     * 写失败时仅记录日志，不阻塞读路径。
     */
    public class BlockWriteBehind {

        private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "cache-writer");
            t.setDaemon(true);
            return t;
        });

        private final Set<Integer> pendingWrites = ConcurrentHashMap.newKeySet();
        private volatile boolean shutdown;

        private BlockWriteBehind() {
        }

        /**
         * 提交异步写任务。
         *
         * 去重检查：同一 blockIndex 已在队列中则跳过。
         * 已关闭时静默拒绝（不抛异常）。
         *
         * @param blockIndex 块索引
         * @param data       块数据
         */
        public void submitWrite(int blockIndex, byte[] data) {
            if (shutdown) {
                Log.w(TAG, "BlockWriteBehind 已关闭，拒绝写入: blockIndex=" + blockIndex);
                return;
            }
            if (!pendingWrites.add(blockIndex)) {
                // 同一块已在队列中，去重
                return;
            }
            executor.submit(() -> {
                try {
                    saveBlock(blockIndex, data);
                    Log.d(TAG, "异步缓存块完成: blockIndex=" + blockIndex
                            + ", size=" + data.length);
                } catch (Exception e) {
                    Log.e(TAG, "异步缓存块失败: blockIndex=" + blockIndex, e);
                } finally {
                    pendingWrites.remove(blockIndex);
                }
            });
        }

        /**
         * 优雅关闭：不再接受新任务，当前排队任务不再执行。
         * shutdown 后未开始执行的任务将被丢弃（未写入的块下次从 WebDAV 重新获取）。
         */
        public void shutdown() {
            shutdown = true;
            executor.shutdown();
        }

        /**
         * 检查是否已关闭
         */
        public boolean isShutdown() {
            return shutdown;
        }

        /**
         * 等待所有已提交的写任务完成。
         * 用于测试验证，生产代码不应调用。
         */
        void awaitIdle() {
            while (!pendingWrites.isEmpty()) {
                Thread.yield();
            }
        }
    }
}
