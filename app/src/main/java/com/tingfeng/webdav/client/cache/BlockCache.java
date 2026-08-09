package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.io.FileUtil;

/**
 * 会话级缓存（第 3 层缓存机制，替代旧 StreamCacheProxy 的索引/限流/清理职责）——
 * 每播放会话 1 实例，与请求级 SegmentReader 状态隔离（架构重构核心决策）。
 * <p>
 * 职责：
 * <ul>
 *   <li>内存块索引 {@code cachedBlocks}：{@code {cacheDir}/{blockIndex}.cache} 命中判定</li>
 *   <li>构造时磁盘索引重建（跨会话缓存复用）：扫描 *.cache 解析块号——上次会话写入的
 *       1MB 块本次会话直接命中（1MB 缓存块思路完整语义：缓存不因会话结束而失效）</li>
 *   <li>会话级限流 {@code requestGate}：Semaphore(3)，tryAcquire(4s) 超时放行
 *       （防御非硬约束，避免播放器被阻塞；经验继承 #3）</li>
 *   <li>活跃目录保护（经验继承 #4）：静态注册表，构造注册 + close 注销，
 *       Cleaner 清理时跳过活跃目录（播放中缓存块不清理）</li>
 *   <li>幽灵索引同步（经验继承 #5）：CACHED 段打开失败 → SegmentReader 回调
 *       {@link #removeBlock(int)}，文件与索引保持一致</li>
 *   <li>异步落盘：{@link CacheWriter}（.tmp → rename 原子落盘）+ 完成回调更新索引</li>
 *   <li>10s 周期清理：{@link Cleaner} 全局单例引用计数（经验继承 #8）</li>
 * </ul>
 */
public class BlockCache {

    /** 块大小：1MB（用户确认保留）——复用 Segment 公开常量，段模型与缓存层单一来源 */
    public static final long BLOCK_SIZE = Segment.BLOCK_SIZE;

    private static final String TAG = "BlockCache";

    /** 同文件并发请求上限：超过部分等待（≤4s）后放行，防御 CDN 并发 TLS 握手限流 */
    private static final int MAX_CONCURRENT_REQUESTS = 3;
    /** 限流等待上限：超时放行（防御非硬约束，避免播放器被阻塞） */
    private static final long REQUEST_LIMIT_WAIT_MS = 4000;

    /**
     * 活跃播放目录注册表（静态）：记录所有正在播放的 BlockCache 缓存目录。
     * Cleaner 清理时跳过这些目录，避免播放中按 mtime 清理正在使用的缓存块（seek 卡死根因）。
     * key 统一为 File.getAbsolutePath()（路径分隔符规范化，兼容 Windows/Unix）。
     * 生命周期：构造时注册，close() 时注销；多实例并发播放互不干扰。
     */
    private static final Set<String> ACTIVE_DIRS = ConcurrentHashMap.newKeySet();

    private final String cacheDir;
    private final String fileId;

    /** 内存缓存索引：已在本地缓存的块索引集合。实时更新，无需文件系统查询。 */
    private final Set<Integer> cachedBlocks = ConcurrentHashMap.newKeySet();

    /** 同文件并发请求信号量：许可由上层（BlockCacheStreamSource）tryAcquire/release 管理 */
    private final Semaphore requestGate = new Semaphore(MAX_CONCURRENT_REQUESTS);

    /** 单线程异步落盘（tmp → cache 原子重命名，幂等） */
    private final CacheWriter writer;
    /** 全局清理任务（单例 + 引用计数） */
    private final Cleaner cleaner;

    private volatile boolean closed;

    /**
     * @param cacheDir     本文件缓存目录（{baseCacheDir}/stream_cache/{fileId}）
     * @param baseCacheDir 缓存根目录（stream_cache 的父目录，Cleaner 扫描根）
     * @param fileId       文件唯一标识（md5，日志标识用）
     */
    public BlockCache(String cacheDir, String baseCacheDir, String fileId) {
        this.cacheDir = cacheDir;
        this.fileId = fileId;
        FileUtil.mkdir(cacheDir);
        cleanupStaleTmp();
        rebuildIndexFromDisk();

        this.writer = new CacheWriter(cacheDir, this::onWriteCompleted);
        this.cleaner = Cleaner.acquire(baseCacheDir);
        // 活跃目录注册：构造注册 + close 注销（Cleaner 跳过播放中目录）
        ACTIVE_DIRS.add(new File(cacheDir).getAbsolutePath());
        Log.i(TAG, "BlockCache 初始化: fileId=" + fileId + ", cacheDir=" + cacheDir
                + ", 磁盘索引=" + cachedBlocks.size() + " 个块");
    }

    /**
     * 清理残留的 .tmp 文件（上次异常退出留下的；正常路径 CacheWriter 失败时已自清理）
     */
    private void cleanupStaleTmp() {
        File dir = new File(cacheDir);
        File[] tmps = dir.listFiles((d, name) -> name.endsWith(".tmp"));
        if (tmps == null) return;
        for (File t : tmps) t.delete();
    }

    /**
     * 内存索引磁盘重建：扫描 {cacheDir}/*.cache 解析块号填入 cachedBlocks
     * （等价旧 initCachedBlocks，跨会话缓存复用）。后续写入经 CacheWriter 完成回调实时更新。
     */
    private void rebuildIndexFromDisk() {
        File dir = new File(cacheDir);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".cache"));
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            if (dot <= 0) continue;
            try {
                cachedBlocks.add(Integer.parseInt(name.substring(0, dot)));
            } catch (NumberFormatException ignored) {
                // 非数字前缀的 .cache 文件（异常残留）不建立索引
            }
        }
    }

    /** CacheWriter 写入完成回调 → 更新内存索引（后续请求直接命中） */
    private void onWriteCompleted(int blockIndex) {
        cachedBlocks.add(blockIndex);
        Log.d(TAG, "缓存索引更新: block=" + blockIndex);
    }

    // ════════════════════════════════════════════════════════════════
    // 核心方法（包内可见，由同包 BlockCacheStreamSource/NetworkSegmentStream 调用）
    // ════════════════════════════════════════════════════════════════

    /** 块是否已缓存（内存索引 O(1)，不做文件系统查询） */
    boolean isCached(int blockIndex) {
        return cachedBlocks.contains(blockIndex);
    }

    /**
     * 移除块索引（幽灵索引同步）：CACHED 段打开失败（文件丢失/被清理）时由
     * SegmentReader 缓存丢失回调调用，保证内存索引与文件系统一致。
     */
    void removeBlock(int blockIndex) {
        cachedBlocks.remove(blockIndex);
        Log.d(TAG, "幽灵索引移除: block=" + blockIndex);
    }

    /** 提交异步落盘（NetworkSegmentStream 完整 1MB 块触发） */
    void submitWrite(int blockIndex, byte[] data) {
        if (closed) {
            Log.w(TAG, "BlockCache 已关闭, 拒绝落盘 block=" + blockIndex);
            return;
        }
        writer.submit(blockIndex, data);
    }

    /**
     * 尝试获取请求级限流许可：tryAcquire(4s) 超时放行（返回 false 表示未拿到，
     * 上层仍继续请求但不注册释放回调——防御非硬约束 + 防负许可）。
     */
    boolean tryAcquireGate() {
        try {
            return requestGate.tryAcquire(REQUEST_LIMIT_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 释放限流许可（仅拿到许可的上层注册释放回调，防负许可） */
    void releaseGate() {
        requestGate.release();
    }

    /**
     * 关闭会话级缓存：停止异步落盘 + 释放清理任务引用 + 活跃目录注销。
     * 幂等。
     */
    public void close() {
        if (closed) return;
        closed = true;
        writer.shutdown();
        cleaner.release();
        // 活跃目录注销：关闭后下一轮 10s 扫描即可正常清理过期缓存（10s 延迟可接受）
        ACTIVE_DIRS.remove(new File(cacheDir).getAbsolutePath());
        Log.i(TAG, "BlockCache 关闭: fileId=" + fileId);
    }

    /**
     * 检查目录是否为活跃播放目录（Cleaner 清理时调用：活跃目录整体跳过）。
     *
     * @param dirPath 目录绝对路径（File.getAbsolutePath() 规范化）
     */
    public static boolean isActiveDir(String dirPath) {
        return ACTIVE_DIRS.contains(dirPath);
    }
}
