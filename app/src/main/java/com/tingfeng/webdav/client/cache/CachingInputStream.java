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
 * 带缓存触发器的网络输入流。
 * <p>
 * 核心机制：
 * <ol>
 *   <li>2MB 内部读缓冲区，从 WebDAV HTTP Range 响应读取数据</li>
 *   <li>数据流经缓冲区时，自动检测完整的 1MB 块边界</li>
 *   <li>检测到完整块 → 同步复制块数据 → 提交 AsyncCacheWriter 异步写入 <pre>{blockIndex}.tmp → {blockIndex}.cache</pre></li>
 *   <li>流关闭时立即取消网络请求，不等待缓存写入完成</li>
 * </ol>
 * <p>
 * 缓存触发时机：fillBuffer() 从网络读取数据后立即检查，此时数据还在缓冲区、未被消费。
 * 这保证了在消费者读取之前就捕获完整块。
 */
public class CachingInputStream extends InputStream {

    private static final String TAG = "CachingInputStream";

    /** 内部缓冲区大小：2MB */
    static final int BUFFER_SIZE = 2 * 1024 * 1024;
    /** 块大小：1MB */
    static final long BLOCK_SIZE = 1 * 1024 * 1024L;

    // ────────────────────────── 网络 ──────────────────────────
    private final InputStream networkStream;
    private final Call currentCall;

    // ────────────────────────── 段区间信息 ──────────────────────────
    private final long segmentStart;    // 文件绝对起始偏移（包含）
    private final long segmentEnd;      // 文件绝对结束偏移（不包含）
    private final long totalLength;     // 文件总长度

    // ────────────────────────── 位置跟踪 ──────────────────────────
    private long position;              // 消费者已读取到的绝对文件偏移
    private long streamPosition;        // 已从网络读取到的绝对文件偏移

    // ────────────────────────── 2MB 缓冲区 ──────────────────────────
    private final byte[] buf = new byte[BUFFER_SIZE];
    private int bufPos;                 // 缓冲区读取位置
    private int bufEnd;                 // 缓冲区有效数据结束位置
    private boolean streamEnded;        // 网络流已结束

    // ────────────────────────── 缓存触发器 ──────────────────────────
    private int triggerBlockIdx;        // 下一个待触发缓存检查的块索引
    private final AsyncCacheWriter cacheWriter;

    // ────────────────────────── 状态 ──────────────────────────
    private volatile boolean closed;
    private boolean eof;

    /**
     * 构造 CachingInputStream。
     * <p>
     * 立即发起 HTTP Range 请求到 WebDAV 服务器，并预填缓冲区。
     *
     * @param url          WebDAV 请求地址
     * @param username     WebDAV 用户名
     * @param password     WebDAV 密码
     * @param segmentStart 当前段在文件中的起始偏移（包含）
     * @param segmentEnd   当前段在文件中的结束偏移（不包含）
     * @param totalLength  文件总长度（-1 表示未知，此时不触发缓存）
     * @param cacheWriter  异步缓存写入器（可为 null 表示不缓存）
     * @throws IOException 网络请求失败
     */
    public CachingInputStream(String url, String username, String password,
                              long segmentStart, long segmentEnd, long totalLength,
                              AsyncCacheWriter cacheWriter) throws IOException {
        this.segmentStart = segmentStart;
        this.segmentEnd = segmentEnd;
        this.totalLength = totalLength;
        this.position = segmentStart;
        this.streamPosition = segmentStart;
        this.cacheWriter = cacheWriter;

        // 计算起始触发块索引
        // 如果段不从块边界开始，第一个完整块是下一个块
        long alignedStart = (segmentStart / BLOCK_SIZE) * BLOCK_SIZE;
        this.triggerBlockIdx = (int) (segmentStart / BLOCK_SIZE);
        if (segmentStart > alignedStart) {
            this.triggerBlockIdx++; // 跳过首个不完整的块
        }

        // 发起 HTTP Range 请求
        OkHttpClient client = OKHttpUtil.getClient(username, password);
        // HTTP Range 头使用包含性 end，所以 segmentEnd - 1
        String rangeValue = "bytes=" + segmentStart + "-" + (segmentEnd - 1);
        Request request = new Request.Builder()
                .url(url)
                .header("Range", rangeValue)
                .build();

        this.currentCall = client.newCall(request);
        Response response = currentCall.execute();

        int code = response.code();
        if (code == 416) {
            // Range 超出文件末尾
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

        // 预填缓冲区
        fillBuffer();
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
            currentCall.cancel();
        }
    }

    // ════════════════════════════════════════════════════════════════
    // 缓冲区管理
    // ════════════════════════════════════════════════════════════════

    /**
     * 从网络填充缓冲区，填满后自动触发缓存块检查。
     * <p>
     * 先 compact 将未消费数据移到缓冲区头部，然后从网络读取尽可能多的数据。
     * 新数据到达后立即调用 {@link #triggerAfterFill()} 检查完整块。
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
            int n = networkStream.read(buf, bufEnd, BUFFER_SIZE - bufEnd);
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
     * 检查缓冲区中是否有已完成接收的完整 1MB 块。
     * <p>
     * 触发条件：
     * <ol>
     *   <li>块末尾位置 {@code (triggerBlockIdx+1)*BLOCK_SIZE} 已被网络数据覆盖（streamPosition ≥ 块末尾）</li>
     *   <li>块起始位置 {@code triggerBlockIdx*BLOCK_SIZE} 尚未被消费者读取（position ≤ 块起始）</li>
     *   <li>缓冲区中包含该块的完整数据</li>
     * </ol>
     * <p>
     * 满足条件 → 从缓冲区同步复制块数据 → 提交 AsyncCacheWriter 异步写入。
     */
    private void triggerAfterFill() {
        if (cacheWriter == null) return;          // 无缓存写入器
        if (totalLength <= 0) return;             // 文件总大小未知

        while (true) {
            long blockByteStart = (long) triggerBlockIdx * BLOCK_SIZE;
            long blockByteEnd = Math.min(blockByteStart + BLOCK_SIZE, totalLength);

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
            if (blockSize <= 0) {
                triggerBlockIdx++;
                continue;
            }

            if (bufOffset + blockSize > bufEnd) {
                // 缓冲区数据不足以构成完整块（理论上不会发生，因为 streamPosition ≥ blockByteEnd）
                break;
            }

            // 同步复制块数据并提交异步写入
            byte[] blockData = new byte[blockSize];
            System.arraycopy(buf, bufOffset, blockData, 0, blockSize);
            cacheWriter.submit(triggerBlockIdx, blockData);

            Log.d(TAG, "触发缓存: block=" + triggerBlockIdx
                    + " [" + blockByteStart + ", " + blockByteEnd + ")"
                    + " size=" + blockSize);
            triggerBlockIdx++;
        }
    }
}
