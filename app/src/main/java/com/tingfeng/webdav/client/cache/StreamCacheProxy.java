package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;
import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.io.FileUtil;
import okhttp3.Response;

/**
 * 流缓存代理 — 新架构版本。
 * <p>
 * 核心变化：
 * <ol>
 *   <li><b>移除</b> webdavSemaphore — 由 OkHttp 连接池控制并发</li>
 *   <li><b>移除</b> BlockCacheManager / BlockWriteBehind — 由 AsyncCacheWriter 替代</li>
 *   <li><b>新增</b> Segment 构建 — read() 时先扫描本地缓存，按 CACHED/NETWORK 分段</li>
 *   <li><b>新增</b> CombinedInputStream — 多段拼接输入流</li>
 *   <li><b>新增</b> CachingInputStream — 2MB 缓冲区 + 1MB 块触发器异步写缓存</li>
 *   <li><b>新增</b> CacheCleanupTask — 定时清理过期缓存（2小时）</li>
 * </ol>
 */
public class StreamCacheProxy {

    private static final long BLOCK_SIZE = 1 * 1024 * 1024L;  // 1MB
    private static final String TAG = "StreamCacheProxy";

    private final String cacheDir;
    private final String url;
    private final String userName;
    private final String password;

    private long totalLength = -1;
    private volatile boolean cacheDisabled = false;
    private volatile long cacheDisabledTime = 0;
    private volatile boolean closed = false;
    private long lastAccessTime = System.currentTimeMillis();

    // 新组件
    private AsyncCacheWriter cacheWriter;
    private CacheCleanupTask cleanupTask;
    private volatile boolean cacheWriterInited = false;
    private final Object cacheWriterInitLock = new Object();

    /** 内存缓存索引：已在本地缓存的文件块索引集合。实时更新，无需文件系统查询。 */
    private final Set<Integer> cachedBlocks = ConcurrentHashMap.newKeySet();

    /**
     * @param baseCacheDir 缓存根目录
     * @param fileId       文件唯一标识（md5）
     * @param url          WebDAV 请求地址
     * @param userName     WebDAV 用户名
     * @param password     WebDAV 密码
     */
    public StreamCacheProxy(String baseCacheDir, String fileId,
                            String url, String userName, String password) {
        this.cacheDir = baseCacheDir + "/stream_cache/" + fileId;
        this.url = url;
        this.userName = userName;
        this.password = password;
        FileUtil.mkdir(this.cacheDir);
        cleanupStaleTmp();

        // 启动全局缓存清理（每个 StreamCacheProxy 实例启动一个，
        // 但 ScheduledExecutorService 是共享的 daemon 线程，多个实例也无妨）
        this.cleanupTask = new CacheCleanupTask(baseCacheDir);
        this.cleanupTask.start();
        // 初始化内存缓存索引：扫描已有 .cache 文件
        initCachedBlocks();
    }

    /**
     * 清理残留的 .tmp 文件（上次异常退出留下的）
     */
    private void cleanupStaleTmp() {
        File dir = new File(cacheDir);
        File[] tmps = dir.listFiles((d, name) -> name.endsWith(".tmp"));
        if (tmps == null) return;
        for (File t : tmps) t.delete();
    }

    /**
     * 初始化内存缓存索引：扫描当前目录下所有 .cache 文件，填入 cachedBlocks 集合。
     * 后续缓存写入通过 AsyncCacheWriter 回调实时更新，无需再次扫描。
     */
    private void initCachedBlocks() {
        File dir = new File(cacheDir);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".cache"));
        if (files == null) return;
        for (File f : files) {
            try {
                String name = f.getName();
                int dotIdx = name.lastIndexOf('.');
                if (dotIdx <= 0) continue;
                int idx = Integer.parseInt(name.substring(0, dotIdx));
                cachedBlocks.add(idx);
            } catch (NumberFormatException ignored) {
            }
        }
        Log.d(TAG, "缓存索引初始化完成: " + cachedBlocks.size() + " 个块");
    }

    /**
     * 懒加载 AsyncCacheWriter
     */
    private AsyncCacheWriter ensureCacheWriter() {
        if (cacheWriterInited) return cacheWriter;
        if (totalLength <= 0) return null;
        synchronized (cacheWriterInitLock) {
            if (cacheWriterInited) return cacheWriter;
            if (totalLength <= 0) return null;
            this.cacheWriter = new AsyncCacheWriter(cacheDir, blockIndex -> {
                cachedBlocks.add(blockIndex);
                Log.d(TAG, "缓存索引更新: block=" + blockIndex);
            });
            this.cacheWriterInited = true;
            Log.d(TAG, "AsyncCacheWriter 初始化完成，totalLength=" + totalLength);
        }
        return cacheWriter;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 对外接口
    // ═══════════════════════════════════════════════════════════════════

    /**
     * 读取指定范围的数据流。
     * <p>
     * 新架构流程：
     * <ol>
     *   <li>根据 start/end 计算覆盖的块区间 [start/BLOCK_SIZE ~ end/BLOCK_SIZE]</li>
     *   <li>逐块检查本地缓存文件 {blockIndex}.cache</li>
     *   <li>构建 ReadSegment 列表（合并连续 NETWORK 段）</li>
     *   <li>返回 CombinedInputStream 按序拼接各段</li>
     * </ol>
     *
     * @param start 起始偏移（包含）
     * @param end   结束偏移（包含，null 表示到文件末尾）
     * @return 拼接后的 InputStream
     * @throws IOException 网络请求失败或 416
     */
    public InputStream read(long start, Long end) throws IOException {
        if (cacheDisabled) {
            if (cacheDisabledTime > 0
                    && System.currentTimeMillis() - cacheDisabledTime > TimeUnit.SECONDS.toMillis(60)) {
                cacheDisabled = false;
                cacheDisabledTime = 0;
                Log.w(TAG, "缓存降级超过60秒，自动重置，尝试恢复缓存");
            } else {
                // 缓存降级中，直接抛异常让上层走 readAll
                throw new IOException("cache disabled, fallback to direct");
            }
        }
        lastAccessTime = System.currentTimeMillis();

        long rangeEnd;
        if (end != null) {
            rangeEnd = end;
        } else if (totalLength > 0) {
            rangeEnd = totalLength - 1;
        } else {
            rangeEnd = -1;
        }

        // 416 守卫
        if (totalLength > 0 && start >= totalLength) {
            throw new RangeNotSatisfiableException();
        }

        // 总大小未知时无法分块，降级为 readAll
        if (totalLength <= 0) {
            Log.w(TAG, "totalLength 未知，降级为 readAll");
            return readAll();
        }

        // 构建段列表
        List<ReadSegment> segments = buildSegments(start, rangeEnd);

        if (segments.isEmpty()) {
            Log.w(TAG, "段列表为空，range=[" + start + "," + rangeEnd + "]");
            // 返回空流
            return new java.io.ByteArrayInputStream(new byte[0]);
        }

        Log.d(TAG, "构建 " + segments.size() + " 个段: range=[" + start + "," + rangeEnd
                + "], totalLength=" + totalLength);

        AsyncCacheWriter writer = ensureCacheWriter();

        return new CombinedInputStream(
                segments, url, userName, password,
                cacheDir, writer, totalLength
        );
    }

    /**
     * 直接读取完整内容（绕过缓存层，无分段）。
     * <p>
     * 当 {@link #read(long, Long)} 降级时使用，或外部需要不受限读取时。
     */
    public InputStream readAll() throws IOException {
        lastAccessTime = System.currentTimeMillis();
        Map<String, String> headers = new HashMap<>();
        headers.put("Connection", "Keep-Alive");

        Response response = OKHttpUtil.getResponse(url, userName, password, headers);
        if (response.code() != 200) {
            response.close();
            throw new IOException("服务端返回 " + response.code());
        }

        long contentLength = response.body().contentLength();
        if (contentLength > 0) {
            this.totalLength = contentLength;
        }

        return response.body().byteStream();
    }

    /**
     * 主动探测文件总大小：通过 HEAD 请求获取 Content-Length
     */
    public boolean probeTotalLength() {
        if (totalLength > 0) return true;
        if (closed) return false;

        long length = OKHttpUtil.headContentLength(url, userName, password);
        if (length > 0) {
            totalLength = length;
            Log.d(TAG, "probeTotalLength 成功: totalLength=" + totalLength);
            return true;
        }
        Log.w(TAG, "probeTotalLength 失败");
        return false;
    }

    /**
     * 二次探测文件总大小：通过 Range: bytes=0-0 获取 Content-Range
     */
    public boolean probeTotalLengthWithRange() {
        if (totalLength > 0) return true;
        if (closed) return false;

        try {
            OKHttpUtil.RangeResponse resp = OKHttpUtil.executeRangeRequest(
                    url, userName, password, 0, 0L);
            long length = resp.getTotalLength();
            if (resp.getBody() != null) resp.getBody().close();
            if (length > 0) {
                totalLength = length;
                Log.d(TAG, "probeTotalLengthWithRange 成功: totalLength=" + totalLength);
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "probeTotalLengthWithRange 失败", e);
        }
        return false;
    }

    public void close() {
        closed = true;
        if (cacheWriter != null) {
            cacheWriter.shutdown();
        }
        if (cleanupTask != null) {
            cleanupTask.stop();
        }
    }

    public boolean isCacheDisabled() {
        if (cacheDisabled && cacheDisabledTime > 0
                && System.currentTimeMillis() - cacheDisabledTime > TimeUnit.SECONDS.toMillis(60)) {
            cacheDisabled = false;
            cacheDisabledTime = 0;
            Log.w(TAG, "缓存降级超过60秒，自动重置");
        }
        return cacheDisabled;
    }

    public long getLastAccessTime() { return lastAccessTime; }

    public long getTotalLength() { return totalLength; }

    // ═══════════════════════════════════════════════════════════════════
    // Segment 构建
    // ═══════════════════════════════════════════════════════════════════

    /**
     * 根据请求范围 [start, end] 构建读取段列表。
     * <p>
     * 规则：
     * <ul>
     *   <li>逐块扫描 {@code start/BLOCK_SIZE ~ end/BLOCK_SIZE}</li>
     *   <li>块完全在请求范围内且本地缓存存在 → CACHED</li>
     *   <li>块部分在范围内或未缓存 → NETWORK</li>
     *   <li>连续 NETWORK 块合并为一个段（一次 HTTP 请求）</li>
     *   <li>文件最后一个块（即使不足 1MB）也支持缓存</li>
     * </ul>
     */
    private List<ReadSegment> buildSegments(long start, long end) {
        List<ReadSegment> segments = new ArrayList<>();

        int firstBlock = (int) (start / BLOCK_SIZE);
        int lastBlock = (int) (end / BLOCK_SIZE);

        long cursor = start;
        int blockIdx = firstBlock;

        while (blockIdx <= lastBlock && cursor <= end) {
            long blockStart = (long) blockIdx * BLOCK_SIZE;
            long blockEnd = Math.min(blockStart + BLOCK_SIZE, totalLength);

            long segStart = Math.max(cursor, blockStart);
            long segEnd = Math.min(end + 1, blockEnd); // end+1 because end is inclusive

            if (segStart >= segEnd) {
                blockIdx++;
                continue;
            }

            // 判断该块是否已缓存
            boolean isFullyInRange = (segStart == blockStart && segEnd == blockEnd);
            boolean isFileLastBlock = (blockEnd == totalLength);
            boolean isCacheable = isFullyInRange || isFileLastBlock;
            boolean isCached = isCacheable && isBlockCached(blockIdx);

            if (isCached) {
                // 缓存命中 → 单个块作为一个 CACHED 段
                segments.add(new ReadSegment(ReadSegment.Type.CACHED, segStart, segEnd, blockIdx));
                cursor = segEnd;
                blockIdx++;
            } else {
                // 未命中 → 合并后续连续未命中块为一个 NETWORK 段
                long netStart = cursor;
                long netEnd = segEnd;
                int nextIdx = blockIdx + 1;

                while (nextIdx <= lastBlock) {
                    long nbStart = (long) nextIdx * BLOCK_SIZE;
                    long nbEnd = Math.min(nbStart + BLOCK_SIZE, totalLength);
                    long nsStart = Math.max(cursor, nbStart);
                    long nsEnd = Math.min(end + 1, nbEnd);

                    if (nsStart >= nsEnd) break;

                    boolean nFullyInRange = (nsStart == nbStart && nsEnd == nbEnd);
                    boolean nFileLastBlock = (nbEnd == totalLength);
                    boolean nCacheable = nFullyInRange || nFileLastBlock;
                    boolean nCached = nCacheable && isBlockCached(nextIdx);

                    if (nCached) break; // 遇到缓存块停止合并

                    netEnd = nsEnd;
                    nextIdx++;
                }

                segments.add(new ReadSegment(ReadSegment.Type.NETWORK, netStart, netEnd, blockIdx));
                cursor = netEnd;
                blockIdx = (int) ((netEnd - 1) / BLOCK_SIZE) + 1;
            }
        }

        return segments;
    }

    /**
     * 检查指定块是否已缓存。
     * 基于实时更新的内存索引，不做文件系统查询。
     */
    private boolean isBlockCached(int blockIndex) {
        if (totalLength <= 0) return false;
        return cachedBlocks.contains(blockIndex);
    }


}
