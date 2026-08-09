package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;
import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Response;

/**
 * StreamSource 组装门面（第 4 层集成实现）——代理层（StreamingProxy）与缓存/网络实现的总装。
 * <p>
 * 职责（全部来自 {@link StreamSource} 契约，代理层不感知本类内部细节）：
 * <ul>
 *   <li>总长探测：HEAD → Range: bytes=0-0 两级探测（复用保留的 {@link OKHttpUtil}，经验继承）</li>
 *   <li>段构建：逐块查询 {@link BlockCache#isCached(int)} → CACHED/NETWORK 段
 *       （合并连续 NETWORK 段 ≤32MB 上限；CACHED 块内偏移命中 skip+截断）</li>
 *   <li>读取组装：{@link SegmentReader} + {@link SegmentReader.SegmentOpener} 注入
 *       （CACHED→本地文件流；NETWORK→{@link NetworkSegmentStream} 网络+落盘）</li>
 *   <li>限流守卫：{@link BlockCache#tryAcquireGate()} → 仅拿到许可注册释放回调
 *       （if(gated) 守卫，无对应 release 不注册，防负许可）</li>
 *   <li>幽灵同步：SegmentReader 缓存丢失回调 → {@link BlockCache#removeBlock(int)}</li>
 *   <li>close：关闭会话级缓存（writer.shutdown + cleaner.release + 活跃目录注销）</li>
 *   <li>cancel：取消所有进行中的网络请求（会话关闭时由 close() 调用，防上游滞留）</li>
 * </ul>
 * <p>
 * total 未知（双探失败）→ 直连全量流降级（等价旧 readAll 语义：200 chunked、无缓存）。
 */
public class BlockCacheStreamSource implements StreamSource {

    private static final String TAG = "BlockCacheStreamSource";

    private final BlockCache cache;
    private final String url;
    private final String userName;
    private final String password;
    private final String cacheDir;

    private volatile long totalLength = -1;
    private volatile boolean closed;

    /** 进行中的网络流注册表：cancel() 立即取消；正常关闭由 close 链逐个注销 */
    private final Set<TrackingStream> activeStreams = ConcurrentHashMap.newKeySet();

    /**
     * @param baseCacheDir 缓存根目录（{@code {baseCacheDir}/stream_cache/{fileId}}，Cleaner 扫描根）
     * @param fileId       文件唯一标识（md5）
     * @param url          WebDAV 请求地址
     * @param userName     WebDAV 用户名
     * @param password     WebDAV 密码
     */
    public BlockCacheStreamSource(String baseCacheDir, String fileId, String url,
                                  String userName, String password) {
        this.cacheDir = baseCacheDir + "/stream_cache/" + fileId;
        this.cache = new BlockCache(cacheDir, baseCacheDir, fileId);
        this.url = url;
        this.userName = userName;
        this.password = password;
    }

    @Override
    public long getTotalLength() {
        return totalLength;
    }

    @Override
    public InputStream open(long start, Long end) throws IOException {
        if (closed) {
            throw new IOException("StreamSource 已关闭");
        }
        long requestStart = System.currentTimeMillis();
        // ① 总长探测（HEAD → Range 0-0，仅首次实际发请求；后续直接命中）
        ensureTotalLength();
        // 416 防御守卫（代理层已前置守卫；此处防段构建生成空段/越界段）
        if (totalLength > 0 && start >= totalLength) {
            throw new RangeNotSatisfiableException();
        }
        // total 未知（双探失败）→ 直连全量流降级（200 chunked，等价旧 readAll）
        if (totalLength <= 0) {
            Log.w(TAG, "total 未知（双探失败），降级直连全量流");
            return openDirectStream();
        }
        long rangeEnd = (end != null) ? end : totalLength - 1;
        // ② 段构建（逐块查缓存索引 → CACHED/NETWORK，合并连续 NETWORK ≤32MB）
        List<Segment> segments = buildSegments(start, rangeEnd);
        if (segments.isEmpty()) {
            Log.w(TAG, "段列表为空, range=[" + start + "," + rangeEnd + "]");
            return new ByteArrayInputStream(new byte[0]);
        }
        logSegmentStats(start, rangeEnd, segments);
        // ③ 组装 SegmentReader（每请求独立实例，高频 seek 无跨请求状态累积）
        SegmentReader reader = new SegmentReader(segments);
        reader.setSegmentOpener(new SegmentOpenerImpl());
        // ④ 限流 if(gated) 守卫：仅拿到许可注册释放回调（未拿到不注册，防负许可）
        boolean gated = cache.tryAcquireGate();
        if (gated) {
            reader.setOnClose(cache::releaseGate);
        }
        // ⑤ 幽灵同步：CACHED 段打开失败（文件丢失/损坏）→ 移除内存索引
        reader.setOnCacheMiss(cache::removeBlock);
        Log.i(TAG, "open() 完成: range=[" + start + "," + rangeEnd + "] 段数=" + segments.size()
                + " gated=" + gated + " 耗时=" + (System.currentTimeMillis() - requestStart) + "ms");
        return reader;
    }

    /**
     * 统一探测入口：HEAD 优先，失败后 Range: bytes=0-0 二次探测
     * （解析 Content-Range / 200 学 body 长度——部分 WebDAV 服务（如 123pan）HEAD
     * 不返回 Content-Length 导致 totalLength 未知、降级全量下载无法播放的问题）。
     * <p>
     * 幂等：total 已知或已关闭时直接返回；供 WebdavClientContext.startServer 预探测调用。
     */
    public boolean ensureTotalLength() {
        if (totalLength > 0) {
            return true;
        }
        if (closed) {
            return false;
        }

        long start = System.currentTimeMillis();
        long length = OKHttpUtil.headContentLength(url, userName, password);
        if (length > 0) {
            totalLength = length;
            Log.i(TAG, "HEAD 探测成功: totalLength=" + totalLength
                    + ", 耗时=" + (System.currentTimeMillis() - start) + "ms");
            return true;
        }
        Log.w(TAG, "HEAD 探测失败, 尝试 Range: bytes=0-0 二次探测");
        try {
            OKHttpUtil.RangeResponse resp = OKHttpUtil.executeRangeRequest(
                    url, userName, password, 0, 0L);
            long probeLength = resp.getTotalLength();
            if (resp.getBody() != null) {
                resp.getBody().close();
            }
            if (probeLength > 0) {
                totalLength = probeLength;
                Log.i(TAG, "Range 二次探测成功: totalLength=" + totalLength
                        + ", 耗时=" + (System.currentTimeMillis() - start) + "ms");
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Range 二次探测失败, 耗时=" + (System.currentTimeMillis() - start) + "ms", e);
        }
        return false;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancel();
        cache.close();
    }

    @Override
    public void cancel() {
        for (TrackingStream s : activeStreams) {
            try {
                s.close();
            } catch (IOException e) {
                Log.w(TAG, "取消进行中的网络流异常", e);
            }
        }
        activeStreams.clear();
    }

    // ════════════════════════════════════════════════════════════════
    // Segment 构建
    // ════════════════════════════════════════════════════════════════

    /**
     * 根据请求范围 [start, endInclusive] 构建段列表（按文件偏移升序）。
     * <ul>
     *   <li>逐块扫描 {@code start/BLOCK_SIZE ~ end/BLOCK_SIZE}</li>
     *   <li>块已缓存且请求起点不早于块起点（segStart >= blockStart）→ CACHED
     *       （块内偏移命中，SegmentOpener skip + SegmentReader LimitInputStream 截断）</li>
     *   <li>未缓存 → 合并后续连续未缓存块为单个 NETWORK 段（≤32MB 上限，防大段 CDN 断开）</li>
     *   <li>文件最后一个块（不足 1MB）按实际大小参与段构建</li>
     * </ul>
     *
     * @param start         起始偏移（包含，>= 0）
     * @param endInclusive  结束偏移（包含）
     */
    private List<Segment> buildSegments(long start, long endInclusive) {
        List<Segment> segments = new ArrayList<>();
        if (totalLength <= 0 || endInclusive < start) {
            return segments;
        }

        int firstBlock = (int) (start / Segment.BLOCK_SIZE);
        int lastBlock = (int) (endInclusive / Segment.BLOCK_SIZE);

        long cursor = start;
        int blockIdx = firstBlock;

        while (blockIdx <= lastBlock && cursor <= endInclusive) {
            long blockStart = (long) blockIdx * Segment.BLOCK_SIZE;
            long blockEnd = Math.min(blockStart + Segment.BLOCK_SIZE, totalLength);

            long segStart = Math.max(cursor, blockStart);
            long segEnd = Math.min(endInclusive + 1, blockEnd);

            if (segStart >= segEnd) {
                blockIdx++;
                continue;
            }

            // 缓存命中条件：块已缓存且请求起点不早于块起点（块内偏移命中，skip+截断）
            boolean isCached = cache.isCached(blockIdx) && segStart >= blockStart;

            if (isCached) {
                // 缓存命中 → 单个块作为一个 CACHED 段
                segments.add(new Segment(Segment.Type.CACHED, segStart, segEnd, blockIdx));
                cursor = segEnd;
                blockIdx++;
            } else {
                // 未命中 → 合并后续连续未命中块为一个 NETWORK 段（≤32MB 上限）
                long netStart = cursor;
                long netEnd = segEnd;
                int nextIdx = blockIdx + 1;

                while (nextIdx <= lastBlock) {
                    long nbStart = (long) nextIdx * Segment.BLOCK_SIZE;
                    long nbEnd = Math.min(nbStart + Segment.BLOCK_SIZE, totalLength);
                    long nsStart = Math.max(cursor, nbStart);
                    long nsEnd = Math.min(endInclusive + 1, nbEnd);

                    if (nsStart >= nsEnd) {
                        break;
                    }
                    boolean nCached = cache.isCached(nextIdx) && nsStart >= nbStart;
                    if (nCached) {
                        break;   // 遇到缓存块停止合并
                    }
                    if (nsEnd - netStart > Segment.MAX_NETWORK_SEGMENT_BYTES) {
                        break;   // 段上限守卫：剩余未缓存块由下一轮循环生成下一段
                    }
                    netEnd = nsEnd;
                    nextIdx++;
                }

                segments.add(new Segment(Segment.Type.NETWORK, netStart, netEnd, blockIdx));
                // 大 NETWORK 段（>16MB）诊断日志：仅慢路径输出（正常小范围 seek 不触发）
                if (netEnd - netStart > Segment.MAX_NETWORK_SEGMENT_BYTES / 2) {
                    Log.d(TAG, "生成大 NETWORK 段: [" + netStart + ", " + netEnd + ") len="
                            + (netEnd - netStart) + "B");
                }
                cursor = netEnd;
                blockIdx = (int) ((netEnd - 1) / Segment.BLOCK_SIZE) + 1;
            }
        }
        return segments;
    }

    /** 段分布统计（调试级日志，降噪）：缓存命中 vs 网络拉取，用于诊断 seek 卡死 */
    private void logSegmentStats(long start, long endInclusive, List<Segment> segments) {
        long cachedBytes = 0;
        long networkBytes = 0;
        int cachedCount = 0;
        for (Segment seg : segments) {
            long segLen = seg.getLength();
            if (seg.getType() == Segment.Type.CACHED) {
                cachedBytes += segLen;
                cachedCount++;
            } else {
                networkBytes += segLen;
            }
        }
        Log.d(TAG, "range=[" + start + "," + endInclusive + "] totalLength=" + totalLength
                + " 段数=" + segments.size()
                + " CACHED=" + cachedCount + "段/" + cachedBytes + "B"
                + " NETWORK=" + (segments.size() - cachedCount) + "段/" + networkBytes + "B");
    }

    /**
     * total 未知降级：直连全量流（等价旧 readAll——无 Range、无缓存）。
     * close 统一关闭 Response（防 OkHttp 连接泄漏，经验继承 #1）。
     */
    private InputStream openDirectStream() throws IOException {
        Map<String, String> headers = new HashMap<>();
        headers.put("Connection", "Keep-Alive");
        Response response = OKHttpUtil.getResponse(url, userName, password, headers);
        long contentLength = response.body().contentLength();
        if (contentLength > 0) {
            totalLength = contentLength;
        }
        return new DirectResponseStream(response);
    }

    // ════════════════════════════════════════════════════════════════
    // SegmentOpener 注入（SegmentReader 解耦边界）
    // ════════════════════════════════════════════════════════════════

    /**
     * SegmentOpener 实现：CACHED → 本地缓存文件流（skip 块内偏移）；
     * NETWORK → NetworkSegmentStream（网络+落盘，经 TrackingStream 注册取消兜底）。
     * <p>
     * 缓存文件丢失/损坏 → 返回 null（触发 SegmentReader 幽灵索引同步 + 合并降级网络请求）。
     */
    private class SegmentOpenerImpl implements SegmentReader.SegmentOpener {

        @Override
        public boolean isCached(int blockIndex) {
            return cache.isCached(blockIndex);
        }

        @Override
        public InputStream openCached(Segment seg) throws IOException {
            File file = new File(cacheDir, seg.getBlockIndex() + ".cache");
            if (!file.exists()) {
                return null;   // 缓存丢失（被清理/幽灵索引）→ 幽灵同步 + 合并降级
            }
            try {
                FileInputStream in = new FileInputStream(file);
                // 块内偏移 skip（双向闭环：块起点 = blockIndex * BLOCK_SIZE）
                long skip = seg.getStart() - (long) seg.getBlockIndex() * Segment.BLOCK_SIZE;
                long skipped = 0;
                while (skipped < skip) {
                    long n = in.skip(skip - skipped);
                    if (n <= 0) {
                        break;
                    }
                    skipped += n;
                }
                if (skipped < skip) {
                    // 缓存文件损坏/小于预期（skip 溢出）→ 关闭并降级网络
                    in.close();
                    Log.w(TAG, "缓存文件 skip 溢出（文件损坏/不足）, 降级网络: block="
                            + seg.getBlockIndex());
                    return null;
                }
                return in;
            } catch (IOException e) {
                Log.w(TAG, "打开缓存文件失败, 降级网络: block=" + seg.getBlockIndex(), e);
                return null;
            }
        }

        @Override
        public InputStream openNetwork(Segment seg) throws IOException {
            NetworkSegmentStream stream = new NetworkSegmentStream(url, userName, password,
                    seg.getStart(), seg.getEnd(), totalLength, cache);
            return new TrackingStream(stream);
        }
    }

    /**
     * 网络流跟踪包装：注册到 activeStreams（cancel() 兜底取消）+ close 时注销；
     * 转发 {@link SegmentReader.ResumableStream} 真实区间（SegmentReader 断点续传契约，
     * 被限长包裹的降级网络流同样可被续传守卫识别——SS-2 经验）。
     */
    private final class TrackingStream extends InputStream implements SegmentReader.ResumableStream {

        private final InputStream in;

        TrackingStream(InputStream in) {
            this.in = in;
            activeStreams.add(this);
        }

        @Override
        public int read() throws IOException {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return in.read(b, off, len);
        }

        @Override
        public long getPosition() {
            return (in instanceof SegmentReader.ResumableStream)
                    ? ((SegmentReader.ResumableStream) in).getPosition() : 0;
        }

        @Override
        public long getSegmentEnd() {
            return (in instanceof SegmentReader.ResumableStream)
                    ? ((SegmentReader.ResumableStream) in).getSegmentEnd() : 0;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                activeStreams.remove(this);
            }
        }
    }

    /** 直连响应流：close 统一关闭 Response 归还连接池（防泄漏） */
    private static final class DirectResponseStream extends InputStream {

        private final InputStream in;
        private final Response response;

        DirectResponseStream(Response response) {
            this.in = response.body().byteStream();
            this.response = response;
        }

        @Override
        public int read() throws IOException {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return in.read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                response.close();
            }
        }
    }
}
