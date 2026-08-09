package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;

import java.io.IOException;
import java.io.InputStream;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 网络段流（第 3 层缓存机制，替代旧 CachingInputStream）——WebDAV HTTP Range 响应流。
 * <p>
 * 核心机制：
 * <ol>
 *   <li>2MB 内部读缓冲区，从 Range 响应读取数据，消费者按需读取</li>
 *   <li>数据流经缓冲区时自动检测完整 1MB 块边界 → 同步复制 → {@link BlockCache#submitWrite}
 *       异步落盘（tmp → cache 原子重命名；最后一块 <1MB 按实际大小落盘）</li>
 *   <li>实现 {@link SegmentReader.ResumableStream}：{@link #getPosition()}（消费者已消费
 *       绝对偏移）/ {@link #getSegmentEnd()}（真实段终点）——SegmentReader 断点续传
 *       基于本流真实区间重建（合并降级段时为合并终点，SS-2 契约）</li>
 *   <li>Response/Call 生命周期：close() → cancel + response.close()（防 OkHttp 连接泄漏，
 *       经验继承 #1）</li>
 *   <li>读异常包装 {@link UpstreamStreamException}：代理层据此区分上游失败（500 快速失败）
 *       与客户端断开（静默）</li>
 *   <li>416 先行处理：Range 超出文件末尾 → eof 空流（不抛，由上层语义处理）</li>
 * </ol>
 */
public class NetworkSegmentStream extends InputStream implements SegmentReader.ResumableStream {

    private static final String TAG = "NetworkSegmentStream";

    /** 内部缓冲区大小：2MB */
    static final int BUFFER_SIZE = 2 * 1024 * 1024;

    // ────────────────────────── 网络 ──────────────────────────
    private final InputStream networkStream;
    private final Call currentCall;
    /** HTTP 响应：close() 时关闭，归还 OkHttp 连接池（消除连接泄漏） */
    private Response response;

    // ────────────────────────── 段区间信息 ──────────────────────────
    private final long segmentStart;    // 文件绝对起始偏移（包含）
    private final long segmentEnd;      // 文件绝对结束偏移（不包含，真实段终点）
    private final long totalLength;     // 文件总长度（-1 未知 → 不触发落盘）

    // ────────────────────────── 位置跟踪 ──────────────────────────
    private long position;              // 消费者已读取到的绝对文件偏移（续传起点）
    private long streamPosition;        // 已从网络读取到的绝对文件偏移

    // ────────────────────────── 2MB 缓冲区 ──────────────────────────
    private final byte[] buf = new byte[BUFFER_SIZE];
    private int bufPos;                 // 缓冲区读取位置
    private int bufEnd;                 // 缓冲区有效数据结束位置
    private boolean streamEnded;        // 网络流已结束

    // ────────────────────────── 缓存触发器 ──────────────────────────
    private int triggerBlockIdx;        // 下一个待触发缓存检查的块索引
    private final BlockCache cache;     // 落盘目标（null 表示不落盘）

    // ────────────────────────── 状态 ──────────────────────────
    private volatile boolean closed;
    private boolean eof;

    /**
     * 构造 NetworkSegmentStream：立即发起 HTTP Range 请求并预填缓冲区。
     *
     * @param url          WebDAV 请求地址
     * @param username     WebDAV 用户名
     * @param password     WebDAV 密码
     * @param segmentStart 当前段在文件中的起始偏移（包含）
     * @param segmentEnd   当前段在文件中的结束偏移（不包含，真实段终点）
     * @param totalLength  文件总长度（-1 表示未知，此时不触发缓存）
     * @param cache        会话级缓存（null 表示不落盘）
     * @throws IOException 网络请求失败
     */
    public NetworkSegmentStream(String url, String username, String password,
                                long segmentStart, long segmentEnd, long totalLength,
                                BlockCache cache) throws IOException {
        this.segmentStart = segmentStart;
        this.segmentEnd = segmentEnd;
        this.totalLength = totalLength;
        this.position = segmentStart;
        this.streamPosition = segmentStart;
        this.cache = cache;

        // 计算起始触发块索引：段不从块边界开始时，跳过首个不完整块
        long alignedStart = (segmentStart / Segment.BLOCK_SIZE) * Segment.BLOCK_SIZE;
        this.triggerBlockIdx = (int) (segmentStart / Segment.BLOCK_SIZE);
        if (segmentStart > alignedStart) {
            this.triggerBlockIdx++;
        }

        // 发起 HTTP Range 请求（Range 头使用包含性 end，故 segmentEnd - 1）
        OkHttpClient client = OKHttpUtil.getClient(username, password);
        String rangeValue = "bytes=" + segmentStart + "-" + (segmentEnd - 1);
        Request request = new Request.Builder()
                .url(url)
                .header("Range", rangeValue)
                .build();

        long requestStart = System.currentTimeMillis();
        this.currentCall = client.newCall(request);
        Response response;
        try {
            response = currentCall.execute();
        } catch (IOException e) {
            Log.e(TAG, "Range 请求失败: " + rangeValue
                    + " 耗时=" + (System.currentTimeMillis() - requestStart) + "ms", e);
            throw e;
        }
        Log.i(TAG, "Range 请求完成: " + rangeValue + " code=" + response.code()
                + " 耗时=" + (System.currentTimeMillis() - requestStart) + "ms");
        // 保存 Response 引用：close() 时关闭，归还连接池（消除 OkHttp 连接泄漏）
        this.response = response;

        int code = response.code();
        if (code == 416) {
            // Range 超出文件末尾：先行处理为空流（不抛），上层按语义降级
            response.close();
            this.eof = true;
            this.streamEnded = true;
            this.networkStream = null;
            return;
        }

        if (code != 200 && code != 206) {
            response.close();
            throw new IOException("服务端返回 " + code + " for range " + rangeValue);
        }

        this.networkStream = response.body().byteStream();
        try {
            // 预填缓冲区
            fillBuffer();
        } catch (IOException e) {
            // 预填失败：关闭已持有的 Response 归还连接池（防 123pan 读阶段 RST 高频连接泄漏），再重抛
            // （重抛后由 SegmentReader.openNetworkWithRetry 走 2 次尝试重试，SS-5 修复③）
            // 注：okhttp3 Response.close() 覆写 Closeable.close() 无 throws，不抛 checked 异常
            response.close();
            throw e;
        }
    }

    // ════════════════════════════════════════════════════════════════
    // ResumableStream（SegmentReader 断点续传契约——真实区间转发）
    // ════════════════════════════════════════════════════════════════

    /** 消费者已读取到的绝对文件偏移（断点续传起点，已消费数据无需重发） */
    @Override
    public long getPosition() { return position; }

    /** 流的真实终点（文件绝对偏移，不包含）——合并降级段时为构造传入的合并终点 */
    @Override
    public long getSegmentEnd() { return segmentEnd; }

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
        if (closed) {
            // 流已被外部取消（会话级 cancel 误杀残留场景）：抛上游异常替代静默 -1——
            // 静默截断会破坏 Content-Length 守恒（播放器 hang 放大因素，SS-5 修复②）；
            // 上层 SegmentReader 捕获后走断点续传（≤3 次）或 500 快速失败。
            // 正常路径安全：段正常耗尽时本流不 close（SegmentReader 切换段才 close），
            // reader 级 closed 由 SegmentReader.read() 首行拦截。
            throw new UpstreamStreamException("流已取消（外部 cancel 误杀残留，走断点续传）", null);
        }
        if (eof) return -1;
        if (len == 0) return 0;

        // 缓冲区无数据 → 填充
        if (bufPos >= bufEnd) {
            fillBuffer();
            if (bufPos >= bufEnd) {
                eof = true;
                return -1;
            }
        }

        int available = bufEnd - bufPos;
        int toCopy = Math.min(len, available);
        System.arraycopy(buf, bufPos, b, off, toCopy);
        bufPos += toCopy;
        position += toCopy;
        return toCopy;
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        eof = true;
        if (currentCall != null) {
            currentCall.cancel();   // 先中断进行中的网络读取
        }
        if (response != null) {
            response.close();       // 关闭 body → 归还连接池（消除泄漏）
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 缓冲区管理
    // ════════════════════════════════════════════════════════════════

    /**
     * 从网络填充缓冲区，新数据到达后立即检查完整缓存块。
     * 先 compact 将未消费数据移到头部，然后从网络读取尽可能多的数据。
     */
    private void fillBuffer() throws IOException {
        if (streamEnded) return;

        // Compact: 将未消费数据移到头部
        if (bufPos > 0) {
            int remaining = bufEnd - bufPos;
            if (remaining > 0) {
                System.arraycopy(buf, bufPos, buf, 0, remaining);
            }
            bufEnd = remaining;
            bufPos = 0;
        }

        // 从网络读取数据填充缓冲区
        while (bufEnd < BUFFER_SIZE && !streamEnded) {
            int n;
            try {
                n = networkStream.read(buf, bufEnd, BUFFER_SIZE - bufEnd);
            } catch (IOException e) {
                // 包装为上游异常：代理层据此区分上游失败（500 快速失败）与客户端断开（静默）
                throw new UpstreamStreamException("读取上游 WebDAV 数据失败", e);
            }
            if (n == -1) {
                streamEnded = true;
                // 流结束：检查最后一批数据中的完整块
                triggerAfterFill();
                break;
            }
            bufEnd += n;
            streamPosition += n;

            // 新数据到达 → 触发缓存检查
            triggerAfterFill();
        }

        // 流已结束但还有未消费数据 → 做最后一次检查（可能覆盖末块）
        if (streamEnded && bufEnd > 0) {
            triggerAfterFill();
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 缓存触发器
    // ════════════════════════════════════════════════════════════════

    /**
     * 检查缓冲区中是否有已完成接收的完整 1MB 块，满足条件 → 复制块数据 → 提交异步落盘。
     * <p>
     * 触发条件（继承旧 CachingInputStream 语义）：
     * <ol>
     *   <li>块末尾 {@code (triggerBlockIdx+1)*BLOCK_SIZE} 已被网络数据覆盖（streamPosition ≥ 块末尾）</li>
     *   <li>块起始尚未被消费者读取（position ≤ 块起始）</li>
     *   <li>缓冲区中包含该块完整数据</li>
     * </ol>
     * 最后一块 <1MB 按实际大小（min(块末尾, totalLength)）落盘。
     */
    private void triggerAfterFill() {
        if (cache == null) return;            // 无缓存目标
        if (totalLength <= 0) return;         // 文件总大小未知

        while (true) {
            long blockByteStart = (long) triggerBlockIdx * Segment.BLOCK_SIZE;
            // 防御①：块起始已超出文件末尾 → 终止检查（避免 blockByteStart 巨大导致 (int) 溢出）
            if (blockByteStart >= totalLength) {
                break;
            }
            long blockByteEnd = Math.min(blockByteStart + Segment.BLOCK_SIZE, totalLength);

            // 条件①：网络数据已覆盖到块末尾
            if (streamPosition < blockByteEnd) {
                break; // 还没收到足够的数据
            }

            // 条件②：块起始尚未被消费
            if (position > blockByteStart) {
                // 数据已被消费，无法从缓冲区提取
                triggerBlockIdx++;
                continue;
            }

            // 条件③：缓冲区中包含该块数据
            int bufOffset = (int) (blockByteStart - position);
            int blockSize = (int) (blockByteEnd - blockByteStart);
            // 防御②：合法块大小恒为 (0, 1MB]，超出即 (int) 溢出异常，禁止分配大数组（防 OOM）
            if (blockSize <= 0 || blockSize > Segment.BLOCK_SIZE) {
                triggerBlockIdx++;
                continue;
            }
            // 防御③：缓冲区偏移异常（负偏移或数据不足）→ 终止，等待下轮填充
            if (bufOffset < 0 || bufOffset + blockSize > bufEnd) {
                break;
            }

            // 同步复制块数据并提交异步写入
            byte[] blockData = new byte[blockSize];
            System.arraycopy(buf, bufOffset, blockData, 0, blockSize);
            cache.submitWrite(triggerBlockIdx, blockData);

            Log.d(TAG, "触发缓存: block=" + triggerBlockIdx
                    + " [" + blockByteStart + ", " + blockByteEnd + ")"
                    + " size=" + blockSize);
            triggerBlockIdx++;
        }
    }
}
