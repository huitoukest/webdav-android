package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Semaphore;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IoUtil;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 极简带缓存输入流 — per-block 文件存储 + 同步读 + 异步单线程写。
 * <p>
 * 顺序逐块处理：先检查本地缓存文件 {@code {cacheDir}/{blockNumber}}，
 * 不存在则从 WebDAV 同步读取，读取后提交异步写缓存。
 * <p>
 * 不需要 RangeSplitter、Segment、LazyBlockChain、LOCAL/REMOTE 段切换。
 * 读写都在 HttpServer 工作线程中同步完成，无后台 tee 线程。
 */
public class SimpleCachingInputStream extends InputStream {

    private static final String TAG = "SimpleCachingInputStream";
    static final long BLOCK_SIZE = 1 * 1024 * 1024L;

    // WebDAV 连接参数
    private final String url;
    private final String username;
    private final String password;
    private final Semaphore webdavSemaphore;

    // 当前正在执行的 OkHttp Call，用于 close() 时打断
    private volatile Call currentCall;

    // 缓存参数
    private final String cacheDir;
    private final BlockCacheManager.BlockWriteBehind writeBehind;

    // 文件范围
    private final long totalLength;       // -1 表示未知
    private final long rangeStart;        // 请求起始偏移
    private final long rangeEnd;          // 请求结束偏移，-1 表示开放区间
    private long absolutePosition;        // 当前文件绝对偏移

    // 当前块状态
    private int currentBlockIdx = -1;
    private byte[] blockData;
    private int posInBlock;

    private volatile boolean closed;
    private boolean eof;

    /**
     * 构造极简缓存输入流
     *
     * @param url             WebDAV 请求地址
     * @param username        WebDAV 用户名
     * @param password        WebDAV 密码
     * @param rangeStart      请求起始偏移
     * @param rangeEnd        请求结束偏移（-1 表示开放区间）
     * @param totalLength     文件总大小（-1 表示未知）
     * @param cacheDir        缓存目录
     * @param writeBehind     异步写缓存管理器（可为 null）
     * @param webdavSemaphore WebDAV 并发控制信号量
     */
    public SimpleCachingInputStream(String url, String username, String password,
                                    long rangeStart, long rangeEnd, long totalLength,
                                    String cacheDir,
                                    BlockCacheManager.BlockWriteBehind writeBehind,
                                    Semaphore webdavSemaphore) {
        this.url = url;
        this.username = username;
        this.password = password;
        this.rangeStart = rangeStart;
        this.rangeEnd = rangeEnd;
        this.totalLength = totalLength;
        this.cacheDir = cacheDir;
        this.writeBehind = writeBehind;
        this.webdavSemaphore = webdavSemaphore != null ? webdavSemaphore : new Semaphore(4);
        this.absolutePosition = rangeStart;
    }

    // ========================================================================
    // InputStream 接口实现
    // ========================================================================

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

        int totalRead = 0;
        while (totalRead < len) {
            // 当前块耗尽，加载下一块
            if (blockData == null || posInBlock >= blockData.length) {
                blockData = null;
                loadCurrentBlock();
                if (eof) break;
                if (blockData == null) break;
            }

            int available = blockData.length - posInBlock;

            // 受 rangeEnd 限制（非开放区间时）
            if (rangeEnd >= 0) {
                long remaining = rangeEnd - absolutePosition + 1;
                if (remaining <= 0) {
                    eof = true;
                    break;
                }
                available = (int) Math.min(available, remaining);
            }

            int toCopy = Math.min(len - totalRead, available);
            System.arraycopy(blockData, posInBlock, b, off + totalRead, toCopy);
            posInBlock += toCopy;
            absolutePosition += toCopy;
            totalRead += toCopy;
        }

        return totalRead > 0 ? totalRead : -1;
    }

    @Override
    public long skip(long n) throws IOException {
        if (closed || eof || n <= 0) return 0;

        long toSkip = n;
        if (rangeEnd >= 0) {
            toSkip = Math.min(toSkip, rangeEnd - absolutePosition + 1);
        }
        if (toSkip <= 0) return 0;

        absolutePosition += toSkip;

        // 如果跳过当前块范围，置空 blockData 以便下次加载新块
        if (blockData != null) {
            long blockStart = (long) currentBlockIdx * BLOCK_SIZE;
            if (absolutePosition >= blockStart + blockData.length) {
                blockData = null;
            } else {
                posInBlock = (int) (absolutePosition - blockStart);
            }
        }
        return toSkip;
    }

    @Override
    public int available() throws IOException {
        if (closed || eof || blockData == null) return 0;

        int available = blockData.length - posInBlock;
        if (rangeEnd >= 0) {
            long remaining = rangeEnd - absolutePosition + 1;
            available = (int) Math.min(available, Math.max(0, remaining));
        }
        return Math.max(0, available);
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        blockData = null;
        // 打断正在执行的 OkHttp 请求，线程即时释放
        if (currentCall != null) {
            currentCall.cancel();
            currentCall = null;
        }
    }

    // ========================================================================
    // 核心 — 块加载逻辑
    // ========================================================================

    /**
     * 加载当前 {@code absolutePosition} 所在的块数据。
     * <p>
     * 优先从本地缓存文件 {@code {cacheDir}/{blockNumber}} 读取，
     * 不存在则通过 WebDAV HTTP Range 请求获取，并提交异步写缓存。
     */
    private void loadCurrentBlock() throws IOException {
        if (eof) return;

        // 检查是否超出 rangeEnd
        if (rangeEnd >= 0 && absolutePosition > rangeEnd) {
            eof = true;
            return;
        }

        // 检查是否超出 totalLength
        if (totalLength > 0 && absolutePosition >= totalLength) {
            eof = true;
            return;
        }

        int blockIdx = (int) (absolutePosition / BLOCK_SIZE);
        long blockStart = (long) blockIdx * BLOCK_SIZE;

        // 检查是否超出 totalLength（按块边界）
        if (totalLength > 0 && blockStart >= totalLength) {
            eof = true;
            return;
        }

        this.currentBlockIdx = blockIdx;

        // ---------- 尝试从本地缓存读取 ----------
        File blockFile = new File(cacheDir, String.valueOf(blockIdx));
        if (blockFile.exists()) {
            byte[] cached = FileUtil.readBytes(blockFile);
            // 非末块的数据大小必须为 BLOCK_SIZE，否则视为损坏
            boolean isLastBlock = totalLength > 0 && (blockStart + BLOCK_SIZE >= totalLength);
            if (!isLastBlock && cached.length < BLOCK_SIZE) {
                Log.w(TAG, "缓存块 " + blockIdx + " 大小异常: " + cached.length + " < " + BLOCK_SIZE + "，删除并降级");
                blockFile.delete();
            } else {
                blockData = cached;
                posInBlock = (int) (absolutePosition - blockStart);
                Log.v(TAG, "缓存命中: block=" + blockIdx + ", pos=" + posInBlock + ", size=" + blockData.length);
                return;
            }
        }

        // ---------- 从 WebDAV 同步读取 ----------
        fetchBlockFromWebdav(blockIdx, blockStart);
    }

    /**
     * 从 WebDAV 获取指定块的数据
     */
    private void fetchBlockFromWebdav(int blockIdx, long blockStart) throws IOException {
        long blockEnd;
        if (totalLength > 0) {
            blockEnd = Math.min(blockStart + BLOCK_SIZE - 1, totalLength - 1);
        } else {
            blockEnd = -1; // 开放区间
        }

        try {
            webdavSemaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 WebDAV 信号量中断: block=" + blockIdx, e);
        }
        try {
            // 直接使用 OkHttpClient 创建 Call 以便持有引用用于 cancel
            OkHttpClient client = OKHttpUtil.getClient(username, password);
            String rangeValue = blockEnd >= 0 ? "bytes=" + blockStart + "-" + blockEnd
                    : "bytes=" + blockStart + "-";
            Request request = new Request.Builder()
                    .url(url)
                    .header("Range", rangeValue)
                    .build();

            currentCall = client.newCall(request);
            Response okResponse = currentCall.execute();
            int code = okResponse.code();

            // 处理 416 — 请求超出文件末尾
            if (code == 416) {
                okResponse.close();
                eof = true;
                blockData = null;
                return;
            }

            // 构建 RangeResponse，复用 OKHttpUtil 的解析逻辑
            OKHttpUtil.RangeResponse rangeResponse;
            if (code == 200) {
                long contentLength = okResponse.body().contentLength();
                rangeResponse = new OKHttpUtil.RangeResponse(200, okResponse.body().byteStream(), contentLength);
            } else if (code == 206) {
                String contentRange = okResponse.header("Content-Range");
                long totalLen = OKHttpUtil.parseTotalLength(contentRange, blockStart);
                rangeResponse = new OKHttpUtil.RangeResponse(206, okResponse.body().byteStream(), totalLen);
            } else {
                okResponse.close();
                throw new IOException("Unexpected response code: " + code);
            }

            // 读取完整响应体
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) BLOCK_SIZE);
            try (InputStream body = rangeResponse.getBody()) {
                IoUtil.copy(body, baos);
            }
            blockData = baos.toByteArray();
            posInBlock = (int) (absolutePosition - blockStart);

            Log.d(TAG, "WebDAV 获取: block=" + blockIdx + ", range=[" + blockStart + ","
                    + (blockEnd >= 0 ? blockEnd : "EOF") + "], size=" + blockData.length);

            // ---------- 提交异步写缓存 ----------
            if (blockData.length > 0 && writeBehind != null) {
                writeBehind.submitWrite(blockIdx, blockData);
            }

            // 若返回数据不足 BLOCK_SIZE，且不是因 totalLength 边界导致的末块，
            // 说明已到文件末尾（文件总大小未知的情况）
            if (blockData.length < BLOCK_SIZE && totalLength <= 0) {
                // 后续无更多块
            }
        } finally {
            currentCall = null;
            webdavSemaphore.release();
        }
    }
}
