package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;
import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import cn.hutool.core.thread.ThreadUtil;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 带缓存的自包含同步流数据源（StreamSource 唯一实现）——面向单流线程模型：
 * <ul>
 *   <li>同步阻塞式：一次 {@link #open(long, Long)} 返回的流直接按需从本地缓存块或上游 Range 拉取，
 *       不创建任何线程/线程池/信号量/异步写队列；</li>
 *   <li>块缓存：1MB 块，完整收到的块同步写入 {@link BlockCache}（.tmp → 原子重命名），
 *       下次任意 Range seek 命中后直接从本地文件读取；</li>
 *   <li>严格长度守卫：输出精确限制在请求区间内；上游提前 EOF/读错误抛 {@link UpstreamStreamException}
 *       并从已消费偏移断点续传（有界重试 + 无进展熔断），绝不静默截断（Content-Length 守恒）；</li>
 *   <li>协议健壮性：206 校验 Content-Range 起点，200 忽略 Range 时按文件起点跳过前缀对齐，
 *       416 抛 {@link RangeNotSatisfiableException}，不把错位数据写入缓存；</li>
 *   <li>总长探测：HEAD → Range 0-0 两级，单次 Call 超时 6s，失败指数退避冷却（3s→30s）
 *       避免每个 seek 重复探测阻塞。</li>
 * </ul>
 * 并发安全：请求处理在单流线程串行执行；close()/cancel()/abortCurrentRequest() 可从其他线程调用，
 * 取消在途 OkHttp Call/标记旧流取消（阻塞在 read 的旧流线程立即唤醒退出）；新一轮请求由单流线程处理。
 */
public class BlockCacheStreamSource implements StreamSource {

    private static final String TAG = "BlockCacheStreamSource";

    /** 总长探测失败后的基础冷却（指数退避至 30s）：避免 total 未知时每个 seek 都串行卡在探测上 */
    private static final long PROBE_RETRY_COOLDOWN_MS = 3000;
    private static final long PROBE_RETRY_MAX_COOLDOWN_MS = 30000;
    /** 单次探测 Call 总超时（OkHttp 默认 connect 15s + read 30s 过长，探测失败不能长阻塞流线程） */
    private static final long PROBE_CALL_TIMEOUT_MS = 6000;
    /** 打开上游段的最大尝试次数（共 2 次，500ms 间隔） */
    private static final int MAX_OPEN_ATTEMPTS = 2;
    private static final long RETRY_DELAY_MS = 500;
    /**
     * 单个连续缺失块 run 的上游拉取上限：8MB（8 块）。
     * 优先于同级 CDN/网关连接截断能力：截断后从断点续传，run 上限越小需要的续传越少。
     */
    private static final long MAX_RUN_BYTES = 8L * BlockCache.BLOCK_SIZE;
    /**
     * 单个 run 内断点续传次数上限（防止服务端持续短响应导致无限重试）。
     * 8MB run 按 256KB 截断需 32 段；同一位置无进展连续 2 次另行熔断（防死循环）。
     */
    private static final int MAX_RESUMES_PER_RUN = 32;
    /** 上游读缓冲 */
    private static final int READ_TMP_SIZE = 64 * 1024;

    private final BlockCache cache;
    private final String url;
    private final String userName;
    private final String password;

    private volatile long totalLength = -1;
    private volatile boolean closed;
    private volatile boolean cancelled;
    /** 下次允许探测的时间点（由 probeLock 保护写入；volatile 供无锁快速返回） */
    private volatile long nextProbeAllowedAt;
    /** 连续探测失败次数（probeLock 保护） */
    private int probeFailCount;

    /** 总长探测互斥（play-pool 预探测与流线程按需探测可能并发触发） */
    private final Object probeLock = new Object();
    /** 在途 Call 注册（close/cancel 取消，唤醒阻塞读） */
    private final Object callLock = new Object();
    private final Set<Call> activeCalls = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** 当前数据请求流（单流线程同一时刻至多一个；新请求抢占时由其他线程标记取消） */
    private volatile InputStream activeDataStream;
    /** 抢占版本号：消解「新请求到达恰逢旧请求 open 过程中」的竞态 */
    private final AtomicLong abortVersion = new AtomicLong();
    /** 当前请求已被新请求抢占取消（abortCurrentRequest 置位，beginRequest 清除） */
    private volatile boolean requestAborted;

    /**
     * @param baseCacheDir 缓存根目录（{baseCacheDir}/stream_cache/{fileId}，Cleaner 扫描根）
     * @param fileId       文件唯一标识（md5，含文件版本信息以避免旧内容缓存复用）
     * @param url          WebDAV 请求地址
     * @param userName     WebDAV 用户名
     * @param password     WebDAV 密码
     */
    public BlockCacheStreamSource(String baseCacheDir, String fileId, String url,
                                  String userName, String password) {
        String cacheDir = baseCacheDir + "/stream_cache/" + fileId;
        this.cache = new BlockCache(cacheDir, baseCacheDir, fileId);
        this.url = url;
        this.userName = userName;
        this.password = password;
    }

    // ════════════════════════════════════════════════════════════════
    // StreamSource 接口
    // ════════════════════════════════════════════════════════════════

    @Override
    public long getTotalLength() {
        return totalLength;
    }

    @Override
    public InputStream open(long start, Long end) throws IOException {
        if (isSourceClosed() || requestAborted) {
            throw new IOException("请求已取消（数据源关闭或被新请求抢占）");
        }
        if (start < 0) {
            throw new IOException("非法 Range 起点: " + start);
        }
        if (end != null && end < start) {
            throw new RangeNotSatisfiableException();
        }
        long version = abortVersion.get();
        ensureTotalLength();
        if (isSourceClosed() || requestAborted || abortVersion.get() != version) {
            throw new IOException("请求已取消（数据源关闭或被新请求抢占）");
        }
        long total = totalLength;
        InputStream stream;
        if (total > 0) {
            // 请求区间裁剪（含端点 end；end=null 到文件末尾）
            if (start >= total) {
                throw new RangeNotSatisfiableException();
            }
            long endInclusive = (end == null) ? total - 1 : Math.min(end, total - 1);
            if (endInclusive < start) {
                throw new RangeNotSatisfiableException();
            }
            stream = new CachedRangeInputStream(start, endInclusive + 1, version);
        } else {
            // total 未知（双探失败）：直连上游 Range 透传（无缓存）；open(0,null) 为全量 GET
            // end=Long.MAX_VALUE 时 end+1 溢出 → 视为到 EOF
            Long endExclusive = (end == null || end == Long.MAX_VALUE) ? null : end + 1;
            stream = new UpstreamRangeStream(start, endExclusive, version);
        }
        activeDataStream = stream;
        if (isSourceClosed() || requestAborted || abortVersion.get() != version) {
            // open 期间已被新请求抢占/数据源关闭：立即取消并关闭该流（避免旧请求占住单流线程/泄漏响应）
            abortStreamForPreemption(stream);
            try { stream.close(); } catch (Exception ignored) {}
            throw new IOException("请求已取消（被新请求抢占）");
        }
        return stream;
    }

    @Override
    public void cancel() {
        // 契约：取消所有在途网络请求并终止后续读取（不关闭缓存目录，close() 仍可释放）
        cancelled = true;
        abortCurrentRequest();
    }

    @Override
    public void close() {
        synchronized (callLock) {
            if (closed) return;
            closed = true;
            for (Call call : activeCalls) {
                try { call.cancel(); } catch (Exception ignored) {}
            }
            activeCalls.clear();
        }
        cache.close();
    }

    /**
     * 单流工作线程抢占：新请求到达时取消旧请求的在途网络 Call 并标记旧流取消，
     * 唤醒阻塞在 read 的旧处理器线程（写阻塞另由 HttpServer 关闭旧 exchange 解除）。
     * 不关闭数据源/缓存，后续新请求正常复用。
     */
    @Override
    public void abortCurrentRequest() {
        InputStream current;
        // 版本号自增、标记旧流 aborted、取消 activeCalls 在 callLock 内按序完成：
        // 1) 与 registerCall 串行：抢占后迟到的旧请求 Call 在版本校验处被拒绝；
        // 2) 先标记 aborted 再 cancel Call：旧读线程被唤醒时必然看到 aborted，避免误触发续传。
        synchronized (callLock) {
            requestAborted = true;
            abortVersion.incrementAndGet();
            current = activeDataStream;
            if (current != null) {
                abortStreamForPreemption(current);
            }
            for (Call call : activeCalls) {
                try { call.cancel(); } catch (Exception ignored) {}
            }
        }
    }

    /** 新请求开始（单流工作线程响应新请求前调用）：清除上一请求抢占取消状态 */
    @Override
    public void beginRequest() {
        requestAborted = false;
    }

    private void abortStreamForPreemption(InputStream stream) {
        if (stream instanceof CachedRangeInputStream) {
            ((CachedRangeInputStream) stream).abortForPreemption();
        } else if (stream instanceof UpstreamRangeStream) {
            ((UpstreamRangeStream) stream).abortForPreemption();
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 总长度探测（HEAD → Range 0-0）
    // ════════════════════════════════════════════════════════════════

    /**
     * 幂等探测总长度；失败返回 false 并记录冷却时间。
     * 探测 Call 也注册进 activeCalls，播放关闭/切换时可立即取消。
     */
    @Override
    public boolean ensureTotalLength() {
        if (totalLength > 0) return true;
        if (isSourceClosed() || requestAborted) return false;
        if (System.currentTimeMillis() < nextProbeAllowedAt) return false;
        try {
            return doEnsureTotalLength();
        } catch (RuntimeException e) {
            // 契约：探测失败不抛异常（URL 非法/凭证异常等也降级 total 未知）
            Log.w(TAG, "总长探测异常: " + e.getMessage());
            markProbeFailed();
            return false;
        }
    }

    private boolean doEnsureTotalLength() {
        synchronized (probeLock) {
            if (totalLength > 0) return true;
            if (isSourceClosed() || requestAborted) return false;
            long startAt = System.currentTimeMillis();
            if (startAt < nextProbeAllowedAt) return false;
            long version = abortVersion.get();
            long length = -1;
            try {
                length = probeHead(version);
            } catch (Exception e) {
                Log.w(TAG, "HEAD 探测异常: " + e.getMessage());
            }
            if (length <= 0 && !isSourceClosed() && abortVersion.get() == version) {
                try {
                    length = probeRangeZero(version);
                } catch (Exception e) {
                    Log.w(TAG, "Range 0-0 探测异常: " + e.getMessage());
                }
            }
            if (length > 0) {
                // 先校验初始化缓存索引，再发布 totalLength（open 读取 totalLength > 0 后即可安全查缓存）
                cache.initialize(length);
                totalLength = length;
                probeFailCount = 0;
                nextProbeAllowedAt = 0;
                Log.i(TAG, "总长探测成功: totalLength=" + length
                        + ", 耗时=" + (System.currentTimeMillis() - startAt) + "ms");
                return true;
            }
            if (version != abortVersion.get() || isSourceClosed()) {
                // 被抢占/关闭导致的失败不计入探测退避（避免污染后续新请求的探测）
                return false;
            }
            markProbeFailed();
            Log.w(TAG, "总长探测失败(HEAD→Range 0-0), 耗时="
                    + (System.currentTimeMillis() - startAt) + "ms");
            return false;
        }
    }

    /** 连续失败指数退避（3s→6s→12s→24s→30s 上限），避免慢/坏上游时每个 seek 反复探测阻塞 */
    private void markProbeFailed() {
        synchronized (probeLock) {
            probeFailCount = Math.min(probeFailCount + 1, 5);
            long cooldown = PROBE_RETRY_COOLDOWN_MS << Math.min(probeFailCount - 1, 4);
            if (cooldown > PROBE_RETRY_MAX_COOLDOWN_MS) {
                cooldown = PROBE_RETRY_MAX_COOLDOWN_MS;
            }
            nextProbeAllowedAt = System.currentTimeMillis() + cooldown;
        }
    }

    private long probeHead(long requestVersion) throws IOException {
        OkHttpClient client = OKHttpUtil.getClient(userName, password);
        Request request = new Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")   // 禁用透明压缩，避免总长/字节偏移错位
                .head()
                .build();
        Call call = client.newCall(request);
        call.timeout().timeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        registerCall(call, requestVersion);
        Response response = null;
        try {
            long t0 = System.currentTimeMillis();
            response = call.execute();
            int code = response.code();
            long len = -1;
            if (response.isSuccessful()) {
                // 注意：OkHttp 对 HEAD 响应不承诺 body（promisesBody=false），
                // body().contentLength() 恒为 -1/0，必须直接解析响应头 Content-Length
                len = parseContentLengthHeader(response);
            }
            Log.i(TAG, "HEAD 探测: code=" + code + ", contentLength=" + len
                    + ", 耗时=" + (System.currentTimeMillis() - t0) + "ms");
            return len;
        } finally {
            if (response != null) {
                try { response.close(); } catch (Exception ignored) {}
            }
            unregisterCall(call);
        }
    }

    /**
     * 解析响应头 Content-Length（HEAD 响应 body.contentLength() 不可用，OkHttp 对 HEAD 返回空 body）。
     *
     * @return 长度；缺失/非法返回 -1
     */
    private static long parseContentLengthHeader(Response response) {
        String value = response.header("Content-Length");
        if (value == null) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private long probeRangeZero(long requestVersion) throws IOException {
        OkHttpClient client = OKHttpUtil.getClient(userName, password);
        Request request = new Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-0")
                .build();
        Call call = client.newCall(request);
        call.timeout().timeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        registerCall(call, requestVersion);
        Response response = null;
        try {
            long t0 = System.currentTimeMillis();
            response = call.execute();
            int code = response.code();
            long len = -1;
            if (code == 206) {
                len = OKHttpUtil.parseTotalLength(response.header("Content-Range"), 0);
            } else if (code == 200) {
                // 服务端忽略 Range 返回全量：Content-Length 即文件总长
                len = parseContentLengthHeader(response);
            } else if (code == 416) {
                len = OKHttpUtil.parseTotalLength(response.header("Content-Range"), 0);
            }
            Log.i(TAG, "Range 0-0 探测: code=" + code + ", totalLength=" + len
                    + ", 耗时=" + (System.currentTimeMillis() - t0) + "ms");
            return len;
        } finally {
            if (response != null) {
                try { response.close(); } catch (Exception ignored) {}
            }
            unregisterCall(call);
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 在途 Call 注册（取消唤醒）
    // ════════════════════════════════════════════════════════════════

    void registerCall(Call call, long requestVersion) throws IOException {
        synchronized (callLock) {
            if (isSourceClosed()) {
                call.cancel();
                throw new IOException("StreamSource 已关闭/取消");
            }
            if (requestVersion != abortVersion.get()) {
                // 抢占后的迟到请求：拒绝注册并取消，防止占住单流线程
                call.cancel();
                throw new IOException("请求已取消（被新请求抢占）");
            }
            activeCalls.add(call);
        }
    }

    void unregisterCall(Call call) {
        if (call != null) {
            activeCalls.remove(call);
        }
    }

    boolean isSourceClosed() {
        return closed || cancelled;
    }

    // ════════════════════════════════════════════════════════════════
    // 上游 Range 响应流（协议正确性收敛点）
    // ════════════════════════════════════════════════════════════════

    /**
     * 上游 Range 流：严格输出文件区间 [start, endExclusive)（endExclusive=null 至 EOF）。
     * <ul>
     *   <li>206：校验 Content-Range 起点不晚于请求起点，必要时跳过前缀；</li>
     *   <li>200（服务端忽略 Range）：按文件 0 起点跳过 start 字节对齐，不把错位数据当请求区间；</li>
     *   <li>416：抛 {@link RangeNotSatisfiableException}；其他状态码：{@link UpstreamStreamException}；</li>
     *   <li>提前 EOF：抛 {@link UpstreamStreamException}（绝不静默截断），交由上层断点续传。</li>
     * </ul>
     */
    private final class UpstreamRangeStream extends InputStream {

        private final long start;
        private final Long endExclusive;       // null 表示到 EOF（total 未知直连）
        private final Call call;
        private Response response;
        private InputStream body;
        private long consumed;                 // 已返回给调用方的绝对文件偏移
        private volatile boolean closed;
        private volatile boolean aborted;      // 被新请求抢占（单流线程模型）

        UpstreamRangeStream(long start, Long endExclusive, long requestVersion) throws IOException {
            this.start = start;
            this.endExclusive = endExclusive;
            Request.Builder rb = new Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity");   // 禁用透明压缩，按原始文件偏移读取
            if (!(start == 0 && endExclusive == null)) {
                String range = endExclusive != null
                        ? ("bytes=" + start + "-" + (endExclusive - 1))
                        : ("bytes=" + start + "-");
                rb.header("Range", range);
            }
            Call c = OKHttpUtil.getClient(userName, password).newCall(rb.build());
            this.call = c;
            registerCall(c, requestVersion);

            Response resp = null;
            try {
                long t0 = System.currentTimeMillis();
                try {
                    resp = c.execute();
                } catch (IOException e) {
                    throw new UpstreamStreamException("Range 请求失败: " + rangeDesc(), e);
                }
                int code = resp.code();
                Log.i(TAG, "Range 请求完成: " + rangeDesc() + " code=" + code
                        + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
                if (code == 416) {
                    throw new RangeNotSatisfiableException();
                }
                long responseStart;
                if (code == 206) {
                    // 206 必须带合法 Content-Range（start-end/total）：无法解析/起点晚于请求起点 → 失败，
                    // 绝不把未对齐的响应字节当请求区间输出或写入缓存（防缓存投毒）
                    long[] cr = parseContentRange(resp.header("Content-Range"));
                    if (cr == null || cr[0] < 0 || cr[1] < 0) {
                        throw new UpstreamStreamException("206 响应缺少可解析 Content-Range: "
                                + resp.header("Content-Range") + ", " + rangeDesc(), null);
                    }
                    long crStart = cr[0];
                    long crEnd = cr[1];
                    long crTotal = cr[2];
                    if (crStart > start) {
                        throw new UpstreamStreamException("Content-Range 起点晚于请求起点: respStart="
                                + crStart + ", requestStart=" + start + ", " + rangeDesc(), null);
                    }
                    if (crEnd < start) {
                        throw new UpstreamStreamException("Content-Range 区间不包含请求起点: respEnd="
                                + crEnd + ", requestStart=" + start + ", " + rangeDesc(), null);
                    }
                    long knownTotal = totalLength;
                    if (crTotal > 0 && knownTotal > 0 && crTotal != knownTotal) {
                        throw new UpstreamStreamException("文件总长与探测不一致: contentRangeTotal="
                                + crTotal + ", probedTotal=" + knownTotal + ", " + rangeDesc(), null);
                    }
                    responseStart = crStart;
                } else if (code == 200) {
                    // 服务端忽略 Range，返回全量文件：从 0 起点跳过 start 字节对齐
                    long cl = parseContentLengthHeader(resp);
                    long knownTotal = totalLength;
                    if (cl > 0 && knownTotal > 0 && cl != knownTotal) {
                        throw new UpstreamStreamException("200 响应总长与探测不一致: contentLength="
                                + cl + ", probedTotal=" + knownTotal + ", " + rangeDesc(), null);
                    }
                    responseStart = 0L;
                } else {
                    throw new UpstreamStreamException("上游返回异常状态码 " + code + ", "
                            + rangeDesc(), null);
                }

                long skip = start - responseStart;
                this.response = resp;
                this.body = resp.body().byteStream();
                this.consumed = start;
                if (skip > 0) {
                    skipFully(skip);
                }
            } catch (IOException e) {
                cleanupQuietly(resp);
                if (e instanceof RangeNotSatisfiableException || e instanceof UpstreamStreamException) {
                    throw e;
                }
                throw new UpstreamStreamException("打开上游 Range 流失败: " + rangeDesc(), e);
            }
        }

        private String rangeDesc() {
            return "bytes=" + start + "-" + (endExclusive != null ? (endExclusive - 1) : "");
        }

        private void skipFully(long skip) throws IOException {
            byte[] buf = new byte[Math.min(READ_TMP_SIZE, (int) Math.min(skip, READ_TMP_SIZE))];
            long remaining = skip;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n;
                try {
                    n = body.read(buf, 0, want);
                } catch (IOException e) {
                    if (aborted) {
                        throw new IOException("请求已取消（被新请求抢占）", e);
                    }
                    throw new UpstreamStreamException("跳过上游响应前缀读取失败: skip=" + skip, e);
                }
                if (n < 0) {
                    throw new UpstreamStreamException("上游响应过短，无法跳过前缀: skip=" + skip, null);
                }
                remaining -= n;
            }
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n == -1 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) return -1;
            if (aborted) {
                throw new IOException("请求已取消（被新请求抢占）");
            }
            if (len == 0) return 0;
            if (body == null) return -1;
            int toRead = len;
            if (endExclusive != null) {
                long remaining = endExclusive - consumed;
                if (remaining <= 0) return -1;
                toRead = (int) Math.min(len, remaining);
            }
            int n;
            try {
                n = body.read(b, off, toRead);
            } catch (IOException e) {
                if (aborted) {
                    throw new IOException("请求已取消（被新请求抢占）", e);
                }
                throw new UpstreamStreamException("读取上游数据失败: " + rangeDesc()
                        + ", consumed=" + consumed, e);
            }
            if (n < 0) {
                if (endExclusive != null && consumed < endExclusive) {
                    throw new UpstreamStreamException("上游提前结束(EOF): consumed=" + consumed
                            + ", expectedEnd=" + endExclusive + ", " + rangeDesc(), null);
                }
                return -1;
            }
            consumed += n;
            return n;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            cleanupQuietly(response);
        }

        /** 新请求抢占：标记取消并 cancel 在途 Call（线程安全，唤醒阻塞 read），响应由worker线程 close 清理 */
        void abortForPreemption() {
            aborted = true;
            try {
                call.cancel();
            } catch (Exception ignored) {}
        }

        private void cleanupQuietly(Response resp) {
            try {
                call.cancel();
            } catch (Exception ignored) {}
            Response r = resp != null ? resp : this.response;
            if (r != null) {
                try { r.close(); } catch (Exception ignored) {}
            }
            this.response = null;
            this.body = null;
            unregisterCall(call);
        }
    }

    /**
     * 解析 Content-Range（"bytes start-end/total" 或 "bytes * /total"）。
     *
     * @return [start, end, total]（缺失项/通配 * 为 -1）；格式非法返回 null
     */
    static long[] parseContentRange(String contentRange) {
        if (contentRange == null) return null;
        String h = contentRange.trim().toLowerCase(Locale.ROOT);
        if (!h.startsWith("bytes ")) return null;
        String spec = h.substring(6).trim();
        int slash = spec.indexOf('/');
        if (slash < 0) return null;
        String rangePart = spec.substring(0, slash).trim();
        String totalPart = spec.substring(slash + 1).trim();
        long total;
        if ("*".equals(totalPart)) {
            total = -1;
        } else {
            try {
                total = Long.parseLong(totalPart);
                if (total < 0) return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        long start = -1;
        long end = -1;
        if (!"*".equals(rangePart)) {
            int dash = rangePart.indexOf('-');
            if (dash <= 0 || dash == rangePart.length() - 1) return null;
            try {
                start = Long.parseLong(rangePart.substring(0, dash).trim());
                end = Long.parseLong(rangePart.substring(dash + 1).trim());
                if (start < 0 || end < start) return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new long[]{start, end, total};
    }

    // ════════════════════════════════════════════════════════════════
    // 缓存 + 网络混合范围流（按需同步读取，核心实现）
    // ════════════════════════════════════════════════════════════════

    /**
     * 单请求范围流：[requestStart, requestEndExclusive)。
     * 逐块推进：缓存命中直接读本地块文件；缺失块以连续 run（≤8MB）向上游 Range 拉取，
     * 边收边写给调用方，同时累积满整块后同步落盘；上游中断保留块累积缓冲与读取偏移，
     * 从断点续传不重复下载、不丢失块缓存。
     */
    private final class CachedRangeInputStream extends InputStream {

        private final long requestStart;
        private final long requestEndExclusive;
        private final long total;
        private final long requestVersion;
        private long position;                 // 下一个返回给调用方的文件绝对偏移

        private volatile boolean closed;
        private volatile boolean aborted;      // 被新请求抢占（单流线程模型）

        // ── 本地缓存块读取状态 ──
        private InputStream cachedFile;
        private int cachedFileBlockIdx = -1;

        // ── 上游 run 状态 ──
        private volatile UpstreamRangeStream upstream;
        private long upstreamPos = -1;         // 下一个要从上游读取的文件绝对偏移
        private long runEnd = -1;              // 当前 run 终点（不包含）
        private int resumeCount;
        private int zeroProgressCount;
        private long lastInterruptPos = -1;

        // ── 完整块累积缓冲（复用 1MB，满块同步落盘） ──
        private byte[] blockBuf;
        private int accumBlockIdx = -1;
        private int blockFill;
        private boolean blockCacheable = true;

        private final byte[] readTmp = new byte[READ_TMP_SIZE];

        CachedRangeInputStream(long start, long endExclusive, long requestVersion) {
            this.requestStart = start;
            this.requestEndExclusive = endExclusive;
            this.total = totalLength;
            this.requestVersion = requestVersion;
            this.position = start;
            Log.i(TAG, "打开缓存流: range=[" + start + "," + endExclusive + ") len="
                    + (endExclusive - start) + ", total=" + total);
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n == -1 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) return -1;
            if (aborted || isSourceClosed()) {
                throw new IOException("请求已取消（数据源关闭或被新请求抢占）");
            }
            if (len == 0) return 0;
            if (b == null) throw new NullPointerException();
            if (off < 0 || len > b.length - off) throw new IndexOutOfBoundsException();

            int produced = 0;
            while (produced < len && position < requestEndExclusive) {
                if (aborted || isSourceClosed()) {
                    throw new IOException("请求已取消（数据源关闭或被新请求抢占）");
                }
                long blockStart = (position / BlockCache.BLOCK_SIZE) * BlockCache.BLOCK_SIZE;
                int blockIdx = (int) (blockStart / BlockCache.BLOCK_SIZE);
                long blockEnd = Math.min(blockStart + BlockCache.BLOCK_SIZE, total);

                // ── 1) 本地缓存命中：直接读块文件（块内偏移定位） ──
                if (cachedFile == null && upstream == null && cache.isCached(blockIdx)) {
                    InputStream in = cache.openBlock(blockIdx, (int) (position - blockStart));
                    if (in == null) {
                        // 缓存失效并被移除索引：落到网络路径
                        Log.w(TAG, "缓存块不可用, 降级网络: block=" + blockIdx);
                    } else {
                        cachedFile = in;
                        cachedFileBlockIdx = blockIdx;
                    }
                }
                if (cachedFile != null) {
                    long cap = Math.min(blockEnd, requestEndExclusive) - position;
                    if (cap <= 0) {
                        closeCachedFile();
                        continue;
                    }
                    int want = (int) Math.min(len - produced, cap);
                    int n;
                    try {
                        n = cachedFile.read(b, off + produced, want);
                    } catch (IOException e) {
                        // 缓存块运行期读失败（存储 EIO/外部删除）：失效块并降级网络，从当前位置继续
                        // （未输出任何本块新字节；网络路径前缀阶段会丢弃已输出前缀，不重复输出）
                        Log.w(TAG, "读取缓存块失败, 失效降级网络: block=" + cachedFileBlockIdx, e);
                        cache.invalidateBlock(cachedFileBlockIdx);
                        closeCachedFile();
                        continue;
                    }
                    if (n < 0) {
                        // 运行期缓存文件被截短/删除：失效并降级网络（不静默跳过字节、不中断响应）
                        int bad = cachedFileBlockIdx;
                        Log.w(TAG, "缓存块数据不足, 失效降级网络: block=" + bad
                                + ", position=" + position + ", blockEnd=" + blockEnd);
                        cache.invalidateBlock(bad);
                        closeCachedFile();
                        continue;
                    }
                    position += n;
                    produced += n;
                    if (position >= blockEnd) {
                        closeCachedFile();
                    }
                    continue;
                }

                // ── 2) 未命中：确保上游 run 就绪 ──
                if (upstream == null) {
                    startRun(blockIdx, blockStart, blockEnd);
                } else if (accumBlockIdx != blockIdx && blockFill == 0 && upstreamPos >= blockStart) {
                    // 同一 run 进入下一块：重新绑定累积块号
                    accumBlockIdx = blockIdx;
                    blockCacheable = true;
                }

                // 2a) 块内前缀阶段（seek 落入块中间）：只累积 blockBuf 供缓存，不输出
                if (upstreamPos < position) {
                    long prefixEnd = Math.min(position, Math.min(blockEnd, runEnd));
                    int want = (int) Math.min(READ_TMP_SIZE, prefixEnd - upstreamPos);
                    if (want <= 0) {
                        closeUpstream();
                        continue;
                    }
                    int n = readFromUpstream(readTmp, want);
                    appendBlockBuf(readTmp, n, upstreamPos, blockStart);
                    upstreamPos += n;
                    onUpstreamAdvanced(blockIdx, blockStart, blockEnd);
                    continue;
                }

                // 2b) 输出阶段（upstreamPos == position）
                long effectiveEnd = Math.min(Math.min(blockEnd, runEnd), requestEndExclusive);
                long avail = effectiveEnd - upstreamPos;
                if (avail <= 0) {
                    if (upstreamPos >= runEnd) {
                        closeUpstream();
                    } else {
                        // 防御（正常不应进入）：避免空转死循环
                        closeUpstream();
                    }
                    continue;
                }
                int want = (int) Math.min(READ_TMP_SIZE, Math.min(len - produced, avail));
                int n = readFromUpstream(readTmp, want);
                appendBlockBuf(readTmp, n, upstreamPos, blockStart);
                System.arraycopy(readTmp, 0, b, off + produced, n);
                upstreamPos += n;
                position += n;
                produced += n;
                onUpstreamAdvanced(blockIdx, blockStart, blockEnd);
            }

            if (produced > 0) return produced;
            return position >= requestEndExclusive ? -1 : 0;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            closeCachedFile();
            closeUpstream();
            Log.d(TAG, "缓存流关闭: pos=" + position + ", requestEnd=" + requestEndExclusive);
        }

        /** 新请求抢占：标记取消并 cancel 在途上游 Call（唤醒阻塞 read）；文件/响应由 worker close 清理 */
        void abortForPreemption() {
            aborted = true;
            UpstreamRangeStream u = upstream;
            if (u != null) {
                u.abortForPreemption();
            }
        }

        // ── 缓存块读取状态 ──

        private void closeCachedFile() {
            if (cachedFile != null) {
                try { cachedFile.close(); } catch (IOException ignored) {}
                cachedFile = null;
            }
            cachedFileBlockIdx = -1;
        }

        // ── 上游 run 管理 ──

        /**
         * 为当前缺失块启动连续缺失 run：起点对齐块起点（含 seek 前缀以完整落盘），
         * 终点遇缓存块/请求终点/8MB 上限停止。
         */
        private void startRun(int blockIdx, long blockStart, long blockEnd) throws IOException {
            long limit = Math.min(requestEndExclusive, total);
            // 仅当本次请求覆盖到当前块末尾（块可完整落盘）才对齐块起点回拉前缀；
            // 请求终点落在块内时从 position 直拉，避免只取小块却反复下载整块前缀（seek/小块探测放大）。
            boolean cacheCurrentBlock = limit >= blockEnd;
            long fetchStart = cacheCurrentBlock ? blockStart : position;
            long maxRunEnd = Math.min(limit, fetchStart + MAX_RUN_BYTES);
            long end = Math.min(blockEnd, limit);
            if (cacheCurrentBlock) {
                while (end < maxRunEnd && end % BlockCache.BLOCK_SIZE == 0) {
                    int nextIdx = (int) (end / BlockCache.BLOCK_SIZE);
                    if (cache.isCached(nextIdx)) break;       // 遇到有效缓存块，run 在此边界结束
                    long nextEnd = Math.min(end + BlockCache.BLOCK_SIZE, total);
                    nextEnd = Math.min(nextEnd, limit);
                    if (nextEnd - fetchStart > MAX_RUN_BYTES) break;
                    end = nextEnd;
                    if (nextEnd - (long) nextIdx * BlockCache.BLOCK_SIZE < BlockCache.BLOCK_SIZE) {
                        break;                                 // 末块/请求尾块不完整
                    }
                }
            }
            upstreamPos = fetchStart;
            runEnd = end;
            accumBlockIdx = cacheCurrentBlock ? blockIdx : -1;
            blockFill = 0;
            blockCacheable = cacheCurrentBlock;
            resumeCount = 0;
            zeroProgressCount = 0;
            lastInterruptPos = -1;
            Log.d(TAG, "上游 run: [" + fetchStart + ", " + runEnd + ") len="
                    + (runEnd - fetchStart) + ", cacheBlock=" + cacheCurrentBlock
                    + ", request=[" + requestStart + "," + requestEndExclusive + ")");
            upstream = openUpstreamWithRetry(fetchStart, runEnd);
        }

        private UpstreamRangeStream openUpstreamWithRetry(long start, long endExclusive)
                throws IOException {
            Throwable last = null;
            for (int attempt = 0; attempt < MAX_OPEN_ATTEMPTS; attempt++) {
                if (closed || aborted || isSourceClosed()
                        || requestVersion != abortVersion.get()) {
                    throw new IOException("请求已取消（数据源关闭或被新请求抢占）", last);
                }
                try {
                    return new UpstreamRangeStream(start, endExclusive, requestVersion);
                } catch (RangeNotSatisfiableException e) {
                    throw e;
                } catch (IOException e) {
                    last = e;
                }
                if (closed || aborted || isSourceClosed()
                        || requestVersion != abortVersion.get()) {
                    throw new IOException("请求已取消（数据源关闭或被新请求抢占）", last);
                }
                if (attempt < MAX_OPEN_ATTEMPTS - 1) {
                    Log.w(TAG, "打开上游段失败, " + RETRY_DELAY_MS + "ms 后重试: ["
                            + start + ", " + endExclusive + ")", last);
                    ThreadUtil.sleep(RETRY_DELAY_MS);
                }
            }
            throw new UpstreamStreamException("打开上游段失败: [" + start + ", "
                    + endExclusive + ")", last);
        }

        private int readFromUpstream(byte[] dst, int len) throws IOException {
            while (true) {
                UpstreamRangeStream in = upstream;
                if (in == null) {
                    throw new UpstreamStreamException("上游流未打开: pos=" + upstreamPos, null);
                }
                try {
                    int n = in.read(dst, 0, len);
                    if (n < 0) {
                        throw new UpstreamStreamException("上游流提前结束: upstreamPos="
                                + upstreamPos + ", runEnd=" + runEnd, null);
                    }
                    if (n == 0) {
                        continue;       // 防御 0 字节读导致空转
                    }
                    return n;
                } catch (IOException e) {
                    closeUpstream();
                    if (!(e instanceof UpstreamStreamException)) {
                        // 416 / 抢占取消等普通 IOException：不重试续传，关闭上游后原样上抛
                        throw e;
                    }
                    UpstreamStreamException use = (UpstreamStreamException) e;
                    if (closed || aborted || isSourceClosed()) {
                        throw new IOException("请求已取消（数据源关闭或被新请求抢占）", use);
                    }
                    long stalledAt = upstreamPos;
                    // 无进展熔断：同一位置连续两次续传仍失败 → 放弃，避免请求长时间挂起
                    if (stalledAt == lastInterruptPos) {
                        zeroProgressCount++;
                    } else {
                        zeroProgressCount = 0;
                        lastInterruptPos = stalledAt;
                    }
                    if (zeroProgressCount >= 2) {
                        throw new UpstreamStreamException("上游连续无进展中断: pos=" + stalledAt, use);
                    }
                    resumeCount++;
                    if (resumeCount > MAX_RESUMES_PER_RUN) {
                        throw new UpstreamStreamException("上游中断续传超限("
                                + MAX_RESUMES_PER_RUN + "): pos=" + stalledAt
                                + ", runEnd=" + runEnd, use);
                    }
                    Log.w(TAG, "上游读取中断, 断点续传 #" + resumeCount + ": [" + stalledAt
                            + ", " + runEnd + ")", use);
                    // 保留 blockBuf/blockFill 与 upstreamPos，从断点续传重建上游流
                    upstream = openUpstreamWithRetry(stalledAt, runEnd);
                }
            }
        }

        private void onUpstreamAdvanced(int blockIdx, long blockStart, long blockEnd) {
            if (upstreamPos >= blockEnd) {
                finishBlock(blockIdx, blockStart, blockEnd);
            }
            if (upstream != null && upstreamPos >= runEnd) {
                closeUpstream();
            }
        }

        private void closeUpstream() {
            if (upstream != null) {
                try { upstream.close(); } catch (Exception ignored) {}
                upstream = null;
            }
        }

        // ── 完整块累积 + 同步落盘 ──

        private void appendBlockBuf(byte[] src, int n, long chunkStartAbs, long blockStart) {
            if (!blockCacheable || n <= 0) return;
            int offset = (int) (chunkStartAbs - blockStart);
            if (offset != blockFill || offset < 0
                    || (long) offset + n > BlockCache.BLOCK_SIZE) {
                // 累积不连续（理论上仅防御路径）：放弃本块缓存，不影响输出正确性
                blockCacheable = false;
                return;
            }
            if (blockBuf == null) {
                blockBuf = new byte[(int) BlockCache.BLOCK_SIZE];
            }
            System.arraycopy(src, 0, blockBuf, offset, n);
            blockFill += n;
        }

        private void finishBlock(int blockIdx, long blockStart, long blockEnd) {
            if (blockCacheable && accumBlockIdx == blockIdx && blockBuf != null) {
                long expected = blockEnd - blockStart;
                if (expected > 0 && blockFill == expected) {
                    cache.writeBlock(blockIdx, blockBuf, (int) expected);
                }
            }
            blockFill = 0;
            accumBlockIdx = -1;
            blockCacheable = true;
        }
    }
}
