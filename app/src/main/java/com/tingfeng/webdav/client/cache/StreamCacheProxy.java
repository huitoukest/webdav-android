package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.tingfeng.webdav.client.uil.OKHttpUtil;
import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import cn.hutool.core.io.FileUtil;
import okhttp3.Response;

public class StreamCacheProxy {

    private static final int BLOCK_SIZE = 1 * 1024 * 1024;  // 1MB
    /** 最大并发 WebDAV 请求数 */
    private static final int MAX_CONCURRENT_REQUESTS = 4;

    private final String cacheDir;
    private final String url;
    private final String userName;
    private final String password;
    /** 信号量：控制并发 WebDAV 请求数 ≤ MAX_CONCURRENT_REQUESTS */
    private final Semaphore webdavSemaphore = new Semaphore(MAX_CONCURRENT_REQUESTS);

    private long totalLength = -1;
    private volatile boolean cacheDisabled = false;
    private volatile long cacheDisabledTime = 0;
    private volatile boolean closed = false;
    private long lastAccessTime = System.currentTimeMillis();

    private BlockCacheManager blockManager;
    private volatile boolean blockManagerInitialized = false;
    private final Object blockManagerInitLock = new Object();

    private static final String TAG = "StreamCacheProxy";

    public StreamCacheProxy(String baseCacheDir, String fileId, String url, String userName, String password) {
        this.cacheDir = baseCacheDir + "/stream_cache/" + fileId;
        this.url = url;
        this.userName = userName;
        this.password = password;
        FileUtil.mkdir(this.cacheDir);
        cleanupStaleTmp();
    }

    private void cleanupStaleTmp() {
        File dir = new File(cacheDir);
        File[] tmps = dir.listFiles((d, name) -> name.startsWith(".tmp_"));
        if (tmps == null) return;
        for (File t : tmps) t.delete();
    }

    /**
     * 确保 BlockCacheManager 已初始化（懒加载）
     * 在获取 totalLength 后调用，或在 read() 首次使用时初始化
     */
    private void ensureBlockManagerInitialized() {
        if (blockManagerInitialized) return;
        if (totalLength <= 0) return;
        synchronized (blockManagerInitLock) {
            if (blockManagerInitialized) return;
            if (totalLength <= 0) return;
            this.blockManager = new BlockCacheManager(cacheDir, totalLength);
            this.blockManagerInitialized = true;
            Log.d(TAG, "BlockCacheManager 初始化完成，totalLength=" + totalLength
                    + ", blockCount=" + blockManager.getBlockCount());
        }
    }

    /**
     * 在发现 totalLength 后尝试初始化 BlockCacheManager
     */
    private void tryInitBlockManager() {
        if (blockManagerInitialized) return;
        if (totalLength > 0) {
            ensureBlockManagerInitialized();
        }
    }

    public InputStream read(long start, Long end) throws IOException {
        if (cacheDisabled) {
            if (cacheDisabledTime > 0
                    && System.currentTimeMillis() - cacheDisabledTime > TimeUnit.SECONDS.toMillis(60)) {
                cacheDisabled = false;
                cacheDisabledTime = 0;
                Log.w(TAG, "缓存降级超过60秒，自动重置，尝试恢复缓存");
            } else {
                throw new IOException("cache disabled, fallback to direct");
            }
        }
        lastAccessTime = System.currentTimeMillis();

        // 确保 BlockCacheManager 已初始化（如果 totalLength 已知）
        tryInitBlockManager();

        long rangeEnd;
        if (end != null) {
            rangeEnd = end;
        } else if (totalLength > 0) {
            rangeEnd = totalLength - 1;
        } else {
            rangeEnd = -1; // 开放区间，总大小未知
        }

        // 416 守卫：请求起始位置超出文件总长度（RFC 7233 §4.4）
        if (totalLength > 0 && start >= totalLength) {
            throw new RangeNotSatisfiableException();
        }

        BlockCacheManager.BlockWriteBehind writeBehind =
                blockManagerInitialized ? blockManager.getWriteBehind() : null;

        Log.d(TAG, "SimpleCachingInputStream: range=[" + start + "," + rangeEnd
                + "], totalLength=" + totalLength + ", cacheDir=" + cacheDir);

        return new SimpleCachingInputStream(
                url, userName, password,
                start, rangeEnd, totalLength,
                cacheDir, writeBehind, webdavSemaphore);
    }

    /**
     * 从 WebDAV 直接获取完整内容（无 Range 请求）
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

    public boolean isCacheDisabled() {
        if (cacheDisabled && cacheDisabledTime > 0
                && System.currentTimeMillis() - cacheDisabledTime > TimeUnit.SECONDS.toMillis(60)) {
            cacheDisabled = false;
            cacheDisabledTime = 0;
            Log.w(TAG, "缓存降级超过60秒，自动重置，尝试恢复缓存");
        }
        return cacheDisabled;
    }

    public void close() {
        closed = true;
    }

    public long getLastAccessTime() {
        return lastAccessTime;
    }

    public long getTotalLength() {
        return totalLength;
    }

    /**
     * 主动探测文件总大小：通过 HEAD 请求获取 Content-Length 来设置 totalLength。
     */
    public boolean probeTotalLength() {
        if (totalLength > 0) {
            return true;
        }
        if (closed) {
            return false;
        }
        long length = OKHttpUtil.headContentLength(url, userName, password);
        if (length > 0) {
            totalLength = length;
            tryInitBlockManager();
            Log.d(TAG, "probeTotalLength 成功: totalLength=" + totalLength);
            return true;
        }
        Log.w(TAG, "probeTotalLength 失败，HEAD 请求未返回有效 Content-Length");
        return false;
    }

    /**
     * 二次探测文件总大小：通过 Range: bytes=0-0 请求获取 Content-Range 响应头中的文件总大小。
     */
    public boolean probeTotalLengthWithRange() {
        if (totalLength > 0) {
            return true;
        }
        if (closed) {
            return false;
        }
        try {
            OKHttpUtil.RangeResponse resp = OKHttpUtil.executeRangeRequest(url, userName, password, 0, 0L);
            long length = resp.getTotalLength();
            if (resp.getBody() != null) {
                resp.getBody().close();
            }
            if (length > 0) {
                totalLength = length;
                tryInitBlockManager();
                Log.d(TAG, "probeTotalLengthWithRange 成功: totalLength=" + totalLength);
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "probeTotalLengthWithRange 失败", e);
        }
        return false;
    }
}
