package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * 多段拼接输入流。
 * <p>
 * 接收 {@link ReadSegment} 列表（已按文件偏移排序），按序读取每个段：
 * <ul>
 *   <li>CACHED 段 → 打开 {cacheDir}/{blockIndex}.cache 文件直接读取</li>
 *   <li>NETWORK 段 → 创建 {@link CachingInputStream} 从 WebDAV 获取</li>
 * </ul>
 * <p>
 * 段间无缝拼接，调用方感知为连续的数据流。
 * 调用 close() 时立即关闭当前段流并取消网络请求。
 */
public class CombinedInputStream extends InputStream {

    private static final String TAG = "CombinedInputStream";

    private final List<ReadSegment> segments;
    private final String url;
    private final String username;
    private final String password;
    private final String cacheDir;
    private final AsyncCacheWriter cacheWriter;
    private final long totalLength;

    private int currentSegIdx;
    private InputStream currentStream;
    private volatile boolean closed;

    /**
     * @param segments    按文件偏移排序的段列表
     * @param url         WebDAV 请求地址
     * @param username    WebDAV 用户名
     * @param password    WebDAV 密码
     * @param cacheDir    缓存文件目录
     * @param cacheWriter 异步缓存写入器
     * @param totalLength 文件总长度（-1 表示未知）
     */
    public CombinedInputStream(List<ReadSegment> segments,
                               String url, String username, String password,
                               String cacheDir, AsyncCacheWriter cacheWriter,
                               long totalLength) {
        this.segments = segments;
        this.url = url;
        this.username = username;
        this.password = password;
        this.cacheDir = cacheDir;
        this.cacheWriter = cacheWriter;
        this.totalLength = totalLength;
        this.currentSegIdx = 0;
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

            int n = currentStream.read(b, off, len);
            if (n == -1) {
                // 当前段耗尽，关闭并进入下一段
                closeCurrentStream();
                currentSegIdx++;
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
    }

    // ════════════════════════════════════════════════════════════════
    // 内部方法
    // ════════════════════════════════════════════════════════════════

    /**
     * 打开当前段的输入流
     */
    private InputStream openCurrentSegment() throws IOException {
        if (currentSegIdx >= segments.size()) return null;

        ReadSegment seg = segments.get(currentSegIdx);
        Log.d(TAG, "打开段: " + seg);

        if (seg.getType() == ReadSegment.Type.CACHED) {
            // 从缓存文件读取
            File cacheFile = new File(cacheDir, seg.getBlockIndex() + ".cache");
            if (!cacheFile.exists()) {
                // 缓存文件丢失（可能被清理），降级为网络请求
                Log.w(TAG, "缓存文件丢失: " + cacheFile + "，降级为网络请求");
                return createNetworkStream(seg);
            }
            return new FileInputStream(cacheFile);
        } else {
            // 从网络读取（可能触发缓存写入）
            return createNetworkStream(seg);
        }
    }

    /**
     * 为 NETWORK 段创建网络流
     */
    private InputStream createNetworkStream(ReadSegment seg) throws IOException {
        if (cacheWriter != null && totalLength > 0) {
            // 带缓存触发器的网络流
            return new CachingInputStream(
                    url, username, password,
                    seg.getStart(), seg.getEnd(), totalLength,
                    cacheWriter
            );
        } else {
            // 不带缓存的简单网络流（退化：直接使用 OKHttpUtil）
            // 这种情况应该很少发生，仅当 totalLength 未知或缓存被禁用
            return createSimpleNetworkStream(seg);
        }
    }

    /**
     * 创建纯网络流（无缓存），作为 CachingInputStream 的降级备选
     */
    private InputStream createSimpleNetworkStream(ReadSegment seg) throws IOException {
        try {
            com.tingfeng.webdav.client.uil.OKHttpUtil.RangeResponse resp =
                    com.tingfeng.webdav.client.uil.OKHttpUtil.executeRangeRequest(
                            url, username, password, seg.getStart(), seg.getEnd() - 1);
            return resp.getBody();
        } catch (Exception e) {
            throw new IOException("网络请求失败: range=[" + seg.getStart() + "-" + (seg.getEnd() - 1) + "]", e);
        }
    }

    /**
     * 关闭当前段流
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
}
