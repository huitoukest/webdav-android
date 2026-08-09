package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.function.Consumer;

import cn.hutool.core.thread.ThreadUtil;

/**
 * 多段拼接读取流（第 2 层：读取缓存机制）——每 HTTP 请求一个独立实例，状态隔离，
 * 高频 seek（100+ 次）无跨请求状态累积（架构重构核心决策：请求级实例 vs 旧会话级共享）。
 * <p>
 * 接收 {@link Segment} 列表（按文件偏移排序），按序读取每个段：
 * <ul>
 *   <li>CACHED 段 → {@link SegmentOpener#openCached}（本地文件，skip+截断）；返回 null 表示
 *       缓存文件丢失（被清理/幽灵索引）→ 触发缓存丢失回调 + 合并连续丢失 CACHED 段为单个
 *       NETWORK 段降级（一次请求恢复 seek 目标区域，32MB 上限）</li>
 *   <li>NETWORK 段 → {@link SegmentOpener#openNetwork}（网络+落盘）</li>
 * </ul>
 * <p>
 * 核心防御（继承前 3 个 plan 经验）：
 * <ol>
 *   <li>段打开重试：2 次尝试、500ms 间隔；416（{@link RangeNotSatisfiableException}）先行排除不重试；
 *       closed 时跳过重试（客户端已断开）</li>
 *   <li>断点续传：网络流传输中断（{@link UpstreamStreamException}）→ 基于 currentStream 真实区间
 *       （{@link ResumableStream#getPosition()}/{@link ResumableStream#getSegmentEnd()}）重建，
 *       累计 ≤3 次、段切换重置——不依赖 segments 索引类型/end（合并降级段守卫教训）</li>
 *   <li>限长截断：{@link LimitInputStream} 保证段边界精确输出（CACHED 文件流可能长于段）</li>
 * </ol>
 * <p>
 * 状态隔离：无静态可变状态；close() 关闭当前流 + 释放回调（幂等）。
 */
public class SegmentReader extends InputStream {

    private static final String TAG = "SegmentReader";

    /** 断点续传次数上限：连续 3 次续传仍中断 → 放弃抛上层（500 快速失败），防止死循环 */
    private static final int MAX_RESUME_COUNT = 3;

    /** 段打开重试次数（共 2 次尝试，500ms 间隔）：覆盖 CDN 瞬时限流/网络抖动 */
    private static final int MAX_OPEN_ATTEMPTS = 2;

    /** 段打开重试间隔 */
    private static final long RETRY_DELAY_MS = 500;

    private final List<Segment> segments;
    private SegmentOpener opener;

    private int currentSegIdx;
    private InputStream currentStream;
    private volatile boolean closed;
    /** 流关闭回调（SS-4：释放 BlockCache 请求级限流许可，仅拿到许可时注册） */
    private Runnable onClose;
    /** 缓存丢失回调（SS-4：幽灵索引同步——CACHED 段打开失败时触发，移除 BlockCache 内存索引） */
    private Consumer<Integer> onCacheMiss;
    /** 当前段累计断点续传次数（段切换时重置，防死循环） */
    private int resumeCount;

    /**
     * @param segments 按文件偏移排序的段列表（允许为空 → 空流）
     */
    public SegmentReader(List<Segment> segments) {
        this.segments = segments;
    }

    // ════════════════════════════════════════════════════════════════
    // InputStream 接口
    // ════════════════════════════════════════════════════════════════

    @Override
    public int read() throws IOException {
        byte[] b = new byte[1];
        int n = read(b, 0, 1);
        return n == -1 ? -1 : (b[0] & 0xFF);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (closed) return -1;
        if (segments.isEmpty()) return -1;

        while (currentSegIdx < segments.size()) {
            // 惰性打开当前段的流
            if (currentStream == null) {
                currentStream = openCurrentSegment();
                if (currentStream == null) {
                    currentSegIdx++;
                    continue;
                }
            }

            int n;
            try {
                n = currentStream.read(b, off, len);
            } catch (UpstreamStreamException e) {
                // ★ 断点续传：上游读中断（CDN RST / 读超时）→ 从已消费位置重建段
                //   重建成功后 continue 回到循环头重新读取；重建后首口读再次中断会再次
                //   进入本 catch → resumeCount 继续累加（"累计 ≤3 次"与实现严格一致）
                if (closed) throw e;                              // 播放器已断开不续传
                if (!resumeNetworkSegment(e)) throw e;            // 不可续传/超上限 → 抛上层
                continue;
            }
            if (n == -1) {
                // 当前段耗尽，关闭并进入下一段
                closeCurrentStream();
                currentSegIdx++;
                resumeCount = 0;                                  // 段切换重置续传计数
                continue;
            }
            return n;
        }

        return -1; // 所有段已耗尽
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        closeCurrentStream();
        if (onClose != null) onClose.run();
    }

    // ════════════════════════════════════════════════════════════════
    // 回调注册（由 BlockCacheStreamSource 注入，SegmentReader 不感知缓存/网络实现）
    // ════════════════════════════════════════════════════════════════

    /**
     * 注入段打开器（缓存/网络打开回调，SS-4 由 BlockCacheStreamSource 实现）。
     * 读取前必须注入；未注入时打开段抛 IllegalStateException。
     */
    public void setSegmentOpener(SegmentOpener opener) { this.opener = opener; }

    /**
     * 注册流关闭回调（close 时执行一次，用于释放限流许可等资源）。
     */
    public void setOnClose(Runnable onClose) { this.onClose = onClose; }

    /**
     * 注册缓存丢失回调：CACHED 段打开失败（缓存文件不存在，被清理/幽灵索引）时，
     * 对每个丢失块触发一次，用于从 BlockCache 内存索引移除幽灵索引（文件与索引保持一致）。
     *
     * @param onCacheMiss 接收丢失块索引 blockIndex 的回调
     */
    public void setOnCacheMiss(Consumer<Integer> onCacheMiss) { this.onCacheMiss = onCacheMiss; }

    // ════════════════════════════════════════════════════════════════
    // 内部方法
    // ════════════════════════════════════════════════════════════════

    /**
     * 打开当前段的输入流；返回 null 表示该段无流（正常跳过）。
     */
    private InputStream openCurrentSegment() throws IOException {
        if (currentSegIdx >= segments.size()) return null;

        Segment seg = segments.get(currentSegIdx);
        Log.d(TAG, "打开段: " + seg);

        if (seg.getType() == Segment.Type.CACHED) {
            requireOpener();
            InputStream cached = opener.openCached(seg);
            if (cached == null) {
                // 缓存文件丢失（被清理/幽灵索引）：回调同步索引 + 合并降级网络段
                if (onCacheMiss != null) onCacheMiss.accept(seg.getBlockIndex());
                return openMergedNetworkSegment(seg);
            }
            // ★ 段边界精确输出：缓存文件流可能长于段（块文件 > 段区间）——LimitInputStream
            //   按段长截断，输出精确 seg.getLength() 字节后返回 -1，与固定 Content-Length 严格一致。
            //   （skip 块内偏移由 opener 完成；若 opener 内部降级返回网络流，本流实现 ResumableStream
            //    转发真实区间，续传守卫不受影响）
            return new LimitInputStream(cached, seg.getStart(), seg.getLength());
        } else {
            return openNetworkWithRetry(seg);
        }
    }

    /**
     * 合并降级：当前 CACHED 段丢失，扫描后续连续丢失的 CACHED 段合并为单个 NETWORK 段，
     * 一次网络请求恢复 seek 目标区域（经验继承：合并降级段同样走 2 次尝试重试）。
     * <p>
     * 合并守卫（继承评审结论）：
     * <ul>
     *   <li>遇真实缓存块（{@link SegmentOpener#isCached}）停止合并——真实块由后续 read 循环按 CACHED 打开</li>
     *   <li>合并长度超 {@link Segment#MAX_NETWORK_SEGMENT_BYTES}（32MB）停止——防幽灵索引残留大片时
     *       数百 MB 合并段，剩余丢失段在后续 read 循环触发下一轮合并（多段切分）</li>
     * </ul>
     *
     * @param first 当前丢失的 CACHED 段
     */
    private InputStream openMergedNetworkSegment(Segment first) throws IOException {
        long mergedStart = first.getStart();
        long mergedEnd = first.getEnd();
        int scanIdx = currentSegIdx + 1;
        while (scanIdx < segments.size()
                && segments.get(scanIdx).getType() == Segment.Type.CACHED) {
            Segment next = segments.get(scanIdx);
            if (opener != null && opener.isCached(next.getBlockIndex())) {
                break;              // 遇到真实缓存块停止合并
            }
            // ★ 合并长度上限（32MB 统一常量）：超限停止合并
            if (next.getEnd() - mergedStart > Segment.MAX_NETWORK_SEGMENT_BYTES) break;
            mergedEnd = next.getEnd();
            if (onCacheMiss != null) onCacheMiss.accept(next.getBlockIndex());
            scanIdx++;
        }
        int mergedCount = scanIdx - currentSegIdx;     // ★ 赋值前计算（赋值后恒为 1，日志失真）
        if (mergedCount > 1) {
            // 消费合并的段：跳到合并终点（read() 循环 currentSegIdx++ 后指向 scanIdx）
            currentSegIdx = scanIdx - 1;
            Log.i(TAG, "合并降级: " + mergedCount + " 个段 → NETWORK ["
                    + mergedStart + ", " + mergedEnd + ")");
        }
        // 合并段恰是 seek 目标区域，一次失败即播放失败 → 与 NETWORK 分支同等 2 次尝试重试
        return openNetworkWithRetry(new Segment(Segment.Type.NETWORK, mergedStart, mergedEnd,
                (int) (mergedStart / Segment.BLOCK_SIZE)));
    }

    /**
     * 打开网络段，失败重试 1 次（共 2 次尝试，500ms 间隔）。
     * 416（{@link RangeNotSatisfiableException}）先行排除：不重试、不包装，直达上层 416 分支。
     * 重试仍失败 → 包装 {@link UpstreamStreamException} → 上层 500 快速失败。
     * closed 时跳过重试（客户端已断开）。
     * <p>
     * NETWORK 分支与 CACHED 丢失合并降级分支共用（合并段恰是 seek 目标区域，同等重试保障）。
     */
    private InputStream openNetworkWithRetry(Segment seg) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < MAX_OPEN_ATTEMPTS; attempt++) {
            try {
                requireOpener();
                return opener.openNetwork(seg);
            } catch (RangeNotSatisfiableException e) {
                // ★ 先行排除：416 不重试、不包装，原样抛出直达上层 416 分支
                //   （RangeNotSatisfiableException extends IOException，必须置于 catch(IOException) 之前）
                throw e;
            } catch (IOException e) {
                last = e;
                if (closed || attempt > 0) break;
                Log.w(TAG, "打开网络段失败, " + RETRY_DELAY_MS + "ms 后重试: " + seg, e);
                ThreadUtil.sleep(RETRY_DELAY_MS);   // cn.hutool.core.thread.ThreadUtil（项目偏好 Hutool）
            }
        }
        // 失败链路诊断：resumeCount=0 → 初始打开失败；resumeCount>0 → 断点续传重建失败
        //（段类型/区间已含于 seg.toString()，如 Segment{NETWORK [start, end) len=X block=N}）
        throw new UpstreamStreamException("上游网络段打开失败: " + seg + ", resumeCount=" + resumeCount, last);
    }

    /**
     * 断点续传：当前流为 {@link ResumableStream}（网络流/被限长包裹的降级网络流）时，
     * 从已消费位置重建至【流的真实终点】。
     * <p>
     * 守卫说明（评审缺陷修复）：合并降级路径（openMergedNetworkSegment 合并丢失 CACHED 段）将
     * currentSegIdx 置为被合并的最后一个 CACHED 段索引，此时 segments.get(currentSegIdx)
     * 类型为 CACHED、end 为单 CACHED 段终点（≠ 合并段 mergedEnd）——若守卫依赖
     * seg.getType()/seg.getEnd() 会误拒绝续传（seek 目标区域失效）或用错误 end 重建
     * （数据量不足 → Content-Length 不守恒 → 协议破坏）。故守卫与区间均取自身
     * currentStream（真实 segmentEnd）。
     *
     * @param e 上游读中断异常
     * @return true = 已重建段可继续读取；false = 不可续传（非网络流/已读完/超上限）
     * @throws IOException 重建段打开失败（openNetworkWithRetry 已重试 2 次）
     */
    private boolean resumeNetworkSegment(UpstreamStreamException e) throws IOException {
        if (!(currentStream instanceof ResumableStream)) return false;   // 仅网络流可续传（本地文件流不续传）
        ResumableStream rs = (ResumableStream) currentStream;
        long resumePos = rs.getPosition();               // 消费者已消费偏移（文件绝对偏移）
        long realEnd = rs.getSegmentEnd();               // ★ 真实流终点（合并降级段时为 mergedEnd）
        if (resumePos >= realEnd) return false;          // 已读完 → 走正常段切换
        if (resumeCount >= MAX_RESUME_COUNT) {
            Log.e(TAG, "断点续传超过上限 " + MAX_RESUME_COUNT + " 次, 放弃");
            return false;
        }
        closeCurrentStream();
        resumeCount++;
        Log.w(TAG, "网络段传输中断, 断点续传 #" + resumeCount + ": [" + resumePos + ", " + realEnd + ")");
        // 续传重建走 2 次尝试重试（与打开重试一致）；416 先行排除；
        // blockIndex 用 resumePos 的块号（合并段场景 resumePos 可能跨块，原 blockIndex 仅为首个块号）
        currentStream = openNetworkWithRetry(
                new Segment(Segment.Type.NETWORK, resumePos, realEnd, (int) (resumePos / Segment.BLOCK_SIZE)));
        return true;
    }

    /**
     * 关闭当前段流（幂等）。
     */
    private void closeCurrentStream() {
        if (currentStream != null) {
            try {
                currentStream.close();
            } catch (IOException e) {
                Log.w(TAG, "关闭段流异常", e);
            }
            currentStream = null;
        }
    }

    private void requireOpener() {
        if (opener == null) {
            throw new IllegalStateException("SegmentOpener 未注入（setSegmentOpener 未调用）");
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 嵌套契约
    // ════════════════════════════════════════════════════════════════

    /**
     * 段打开回调——SegmentReader 与缓存/网络实现（BlockCacheStreamSource，SS-4）的解耦边界。
     * SegmentReader 不感知缓存索引/磁盘路径/网络细节，全部经本回调代理。
     */
    public interface SegmentOpener {

        /**
         * 缓存块是否真实存在（合并降级守卫：遇真实缓存块停止合并）。
         * 实现方用内存索引 O(1) 判断；不打开文件。
         */
        boolean isCached(int blockIndex);

        /**
         * 打开本地缓存段流（实现方负责 skip 块内偏移；文件损坏 skip 溢出时实现方可降级返回网络流）。
         *
         * @return 段数据流（SegmentReader 按段长截断包裹）；缓存文件不存在返回 null
         *         （触发 SegmentReader 缓存丢失回调 + 合并降级网络请求）
         */
        InputStream openCached(Segment seg) throws IOException;

        /**
         * 打开网络段流（网络请求 + 落盘，SS-3 NetworkSegmentStream）。
         * 必须返回实现 {@link ResumableStream} 的流（断点续传依赖真实区间）。
         */
        InputStream openNetwork(Segment seg) throws IOException;
    }

    /**
     * 可续传网络流能力——断点续传依赖的最小契约：真实区间查询。
     * 由网络流实现（SS-3 NetworkSegmentStream）以及 {@link LimitInputStream}（转发被截断网络流）
     * 实现；续传守卫与区间均取自身 currentStream，不依赖 segments 索引（合并降级段守卫教训）。
     */
    public interface ResumableStream {

        /** 消费者已消费的文件绝对偏移（断点续传起点） */
        long getPosition();

        /** 流的真实终点（文件绝对偏移，不包含）——合并降级段时为合并终点 mergedEnd */
        long getSegmentEnd();
    }

    /**
     * 限长输入流：最多输出 max 字节后返回 -1，close 传播底层关闭。
     * <p>
     * 防止 CACHED 段读至文件尾（-1）时输出超出上层声明的 Content-Length，
     * 造成数据溢出 / "insufficient bytes written to stream" 协议破坏。
     * <p>
     * 实现 {@link ResumableStream}：当底层为网络流（opener 内部 skip 溢出降级）时，
     * 转发真实区间使断点续传可用（否则被截断包裹的流无法被续传守卫识别）。
     */
    static class LimitInputStream extends InputStream implements ResumableStream {

        private final InputStream in;
        private final long start;      // 文件绝对偏移（段起点）
        private final long max;        // 段长（字节）
        private long remaining;

        LimitInputStream(InputStream in, long start, long max) {
            this.in = in;
            this.start = start;
            this.max = max;
            this.remaining = max;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read();
            if (n >= 0) remaining--;
            return n;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n >= 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException { in.close(); }

        @Override
        public long getPosition() { return start + (max - remaining); }

        @Override
        public long getSegmentEnd() { return start + max; }
    }
}
