package com.tingfeng.webdav.client.cache;

import android.util.Log;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tingfeng.webdav.client.uil.OKHttpUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IoUtil;
import okhttp3.Response;

public class StreamCacheProxy {

    private static final int BLOCK_SIZE = 5 * 1024 * 1024;
    private static final long CACHE_EXPIRE_MILLS = 60 * 60 * 1000L;
    private static final long MAX_TOTAL_CACHE = 2L * 1024 * 1024 * 1024;
    private static final long REDUCE_CACHE_TO = 1536L * 1024 * 1024;
    private static final int LRU_MAX_BLOCKS = 8;
    private static final int PREFETCH_COUNT = 3;
    private static final int TINY_PROBE_SIZE = 64 * 1024;
    private static final int QUEUE_CAPACITY = 64;

    private final String cacheDir;
    private final String fileId;
    private final String binPath;
    private final String idxPath;
    private final String url;
    private final String userName;
    private final String password;
    private final String baseCacheDir;
    private final ReentrantReadWriteLock idxLock = new ReentrantReadWriteLock();
    private final ConcurrentHashMap<Integer, ReentrantLock> blockLocks = new ConcurrentHashMap<>();
    private final LinkedHashMap<Integer, byte[]> lruCache;
    private final Object lruLock = new Object();
    private final ExecutorService prefetchPool = Executors.newSingleThreadExecutor();

    private JSONObject idxData;
    private JSONArray blocks;
    private long totalLength = -1;
    private volatile boolean cacheDisabled = false;
    private volatile boolean closed = false;
    private long lastAccessTime = System.currentTimeMillis();
    private long totalCachedBytes = 0;
    private int consecutiveFailures = 0;

    private static final ScheduledExecutorService CLEANUP = Executors.newScheduledThreadPool(1);
    private static final String TAG = "StreamCacheProxy";

    static {
        CLEANUP.scheduleAtFixedRate(() -> {}, 30, 30, TimeUnit.SECONDS);
    }

    public StreamCacheProxy(String baseCacheDir, String fileId, String url, String userName, String password) {
        this.fileId = fileId;
        this.baseCacheDir = baseCacheDir;
        this.cacheDir = baseCacheDir + "/stream_cache/" + fileId;
        this.binPath = cacheDir + "/cache.bin";
        this.idxPath = cacheDir + "/cache.idx";
        this.url = url;
        this.userName = userName;
        this.password = password;
        this.lruCache = new LinkedHashMap<Integer, byte[]>(LRU_MAX_BLOCKS, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> eldest) {
                return size() > LRU_MAX_BLOCKS;
            }
        };
        FileUtil.mkdir(this.cacheDir);
        cleanupStaleTmp();
        loadOrCreateIndex();
    }

    private void loadOrCreateIndex() {
        idxLock.writeLock().lock();
        try {
            File idxFile = new File(idxPath);
            if (idxFile.exists()) {
                try {
                    String content = FileUtil.readUtf8String(idxPath);
                    idxData = JSON.parseObject(content);
                    blocks = idxData.getJSONArray("blocks");
                    Long tl = idxData.getLong("totalLength");
                    totalLength = tl != null ? tl : -1;
                    totalCachedBytes = 0;
                    if (blocks != null) {
                        for (int i = 0; i < blocks.size(); i++) {
                            JSONObject b = blocks.getJSONObject(i);
                            if (b.getBooleanValue("cached")) {
                                Long sz = b.getLong("size");
                                totalCachedBytes += sz != null ? sz : 0;
                            }
                        }
                    }
                    return;
                } catch (Exception e) {
                    Log.w(TAG, "索引损坏，重建", e);
                    idxFile.delete();
                    new File(binPath).delete();
                }
            }
            idxData = new JSONObject();
            idxData.put("url", url);
            idxData.put("version", 2);
            blocks = new JSONArray();
            idxData.put("blocks", blocks);
            idxData.put("totalLength", -1);
            saveIndex();
        } finally {
            idxLock.writeLock().unlock();
        }
    }

    private void saveIndex() {
        FileUtil.writeUtf8String(idxData.toJSONString(), idxPath);
    }

    private void cleanupStaleTmp() {
        File dir = new File(cacheDir);
        File[] tmps = dir.listFiles((d, name) -> name.startsWith(".tmp_"));
        if (tmps == null) return;
        for (File t : tmps) t.delete();
    }

    private void invalidateAll() {
        idxLock.writeLock().lock();
        try {
            FileUtil.del(binPath);
            blocks.clear();
            totalCachedBytes = 0;
            idxData.put("totalLength", -1);
            saveIndex();
        } finally {
            idxLock.writeLock().unlock();
        }
    }

    public InputStream read(long start, Long end) throws IOException {
        if (cacheDisabled) {
            throw new IOException("cache disabled, fallback to direct");
        }
        lastAccessTime = System.currentTimeMillis();
        long actualEnd = (end != null && end >= start) ? end : start + BLOCK_SIZE - 1;
        int startBlock = (int) (start / BLOCK_SIZE);
        int endBlock = (int) (actualEnd / BLOCK_SIZE);

        if (startBlock != endBlock) {
            byte[] merged = readMerged(start, actualEnd, startBlock, endBlock);
            return new ByteArrayInputStream(merged);
        }

        byte[] cached = getFromMemory(startBlock);
        if (cached != null) {
            int off = (int) (start - (long) startBlock * BLOCK_SIZE);
            int len = (int) (actualEnd - start + 1);
            if (off + len <= cached.length) {
                byte[] result = new byte[len];
                System.arraycopy(cached, off, result, 0, len);
                return new ByteArrayInputStream(result);
            }
        }

        JSONObject blockMeta = getBlockMeta(startBlock);
        if (blockMeta != null && blockMeta.getBooleanValue("cached")) {
            byte[] data = readBlockFromDisk(startBlock);
            if (data != null) {
                addToMemory(startBlock, data);
                int off = (int) (start - (long) startBlock * BLOCK_SIZE);
                int len = (int) (actualEnd - start + 1);
                if (off + len <= data.length) {
                    byte[] result = new byte[len];
                    System.arraycopy(data, off, result, 0, len);
                    return new ByteArrayInputStream(result);
                }
            }
        }

        return fetchAndTee(start, actualEnd, startBlock);
    }

    private byte[] readMerged(long start, long end, int startBlock, int endBlock) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        long pos = start;
        for (int b = startBlock; b <= endBlock && pos <= end; b++) {
            long blockStart = (long) b * BLOCK_SIZE;
            long blockEnd = Math.min(blockStart + BLOCK_SIZE - 1, end);
            InputStream is = read(pos, blockEnd);
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            is.close();
            pos = blockEnd + 1;
        }
        return bos.toByteArray();
    }

    private InputStream fetchAndTee(long start, long end, int blockIdx) throws IOException {
        ReentrantLock lock = blockLocks.computeIfAbsent(blockIdx, k -> new ReentrantLock());
        lock.lock();
        try {
            JSONObject meta = getBlockMeta(blockIdx);
            if (meta != null && meta.getBooleanValue("cached")) {
                byte[] data = readBlockFromDisk(blockIdx);
                if (data != null) {
                    addToMemory(blockIdx, data);
                    int off = (int) (start - (long) blockIdx * BLOCK_SIZE);
                    int len = (int) (end - start + 1);
                    if (off + len <= data.length) {
                        return new ByteArrayInputStream(data, off, len);
                    }
                }
            }

            boolean isProbe = (end - start + 1) <= TINY_PROBE_SIZE;
            long fetchStart = (long) blockIdx * BLOCK_SIZE;
            long fetchEnd = isProbe ? end : fetchStart + BLOCK_SIZE - 1;

            Map<String, String> headers = new HashMap<>();
            headers.put("Range", "bytes=" + fetchStart + "-" + fetchEnd);
            headers.put("Connection", "Keep-Alive");

            Response response;
            try {
                response = OKHttpUtil.getResponse(url, userName, password, headers);
            } catch (IOException e) {
                Log.e(TAG, "网络请求失败: " + url, e);
                JSONObject partialMeta = getBlockMeta(blockIdx);
                if (partialMeta != null && partialMeta.containsKey("saved")) {
                    long saved = partialMeta.getLongValue("saved");
                    if (saved > 0) {
                        byte[] partial = readPartialFromDisk(blockIdx, saved);
                        if (partial != null) {
                            int off = (int) (start - fetchStart);
                            int len = (int) (end - start + 1);
                            if (off + len <= partial.length) {
                                return new ByteArrayInputStream(partial, off, len);
                            }
                        }
                    }
                }
                throw e;
            }

            if (response.code() != 200 && response.code() != 206) {
                response.close();
                throw new IOException("服务端返回 " + response.code());
            }

            if (totalLength <= 0) {
                String contentRange = response.header("Content-Range");
                if (contentRange != null && contentRange.contains("/")) {
                    totalLength = Long.parseLong(contentRange.substring(contentRange.indexOf('/') + 1));
                    idxData.put("totalLength", totalLength);
                    saveIndex();
                } else {
                    totalLength = response.body().contentLength() > 0 ? response.body().contentLength() + fetchStart : -1;
                }
            }

            if (isProbe) {
                byte[] data = response.body().bytes();
                response.close();
                return new ByteArrayInputStream(data);
            }

            BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
            InputStream remoteStream = response.body().byteStream();

            Thread teeThread = new Thread(() -> {
                try {
                    teeToQueue(remoteStream, queue, blockIdx);
                } catch (IOException e) {
                    Log.e(TAG, "Tee写入失败", e);
                } finally {
                    safeClose(remoteStream);
                    response.close();
                }
            }, "tee-" + blockIdx);
            teeThread.setDaemon(true);
            teeThread.start();

            triggerPrefetch(blockIdx + 1);

            return new QueueInputStream(queue);
        } finally {
            lock.unlock();
        }
    }

    private void teeToQueue(InputStream remote, BlockingQueue<byte[]> queue, int blockIdx) throws IOException {
        File tmpFile = new File(cacheDir + "/.tmp_" + blockIdx + "_" + System.currentTimeMillis());
        long written = 0;
        byte[] buf = new byte[8192];
        int len;
        try {
            try (OutputStream tmpOut = FileUtil.getOutputStream(tmpFile)) {
                while ((len = remote.read(buf)) != -1) {
                    byte[] chunk = new byte[len];
                    System.arraycopy(buf, 0, chunk, 0, len);
                    tmpOut.write(chunk);
                    try {
                        queue.put(chunk);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    written += len;
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Tee中断, 已写 " + written + " 字节", e);
        } finally {
            queue.offer(new byte[0]);
            if (written > 0) {
                if (written >= BLOCK_SIZE || isEndOfFile(blockIdx, written)) {
                    solidifyBlock(blockIdx, written, tmpFile);
                } else {
                    savePartialBlock(blockIdx, written, tmpFile);
                }
            }
        }
    }

    private void solidifyBlock(int blockIdx, long size, File tmpFile) {
        byte[] data;
        try {
            data = FileUtil.readBytes(tmpFile);
        } catch (Exception e) {
            Log.e(TAG, "固化读临时文件失败", e);
            return;
        }
        idxLock.writeLock().lock();
        try {
            try (RandomAccessFile bin = new RandomAccessFile(binPath, "rw")) {
                long offset = bin.length();
                bin.seek(offset);
                bin.write(data);

                String chk = md5Hex(data);
                JSONObject meta = new JSONObject();
                meta.put("idx", blockIdx);
                meta.put("offset", offset);
                meta.put("size", size);
                meta.put("cached", true);
                meta.put("ts", System.currentTimeMillis());
                meta.put("chk", chk);

                ensureBlockExists(blockIdx);
                blocks.set(blockIdx, meta);
                totalCachedBytes += size;
                idxData.put("totalLength", totalLength);

                addToMemory(blockIdx, data);
                saveIndex();
            }
            tmpFile.delete();
            consecutiveFailures = 0;
        } catch (IOException e) {
            Log.e(TAG, "固化块失败", e);
            consecutiveFailures++;
            if (consecutiveFailures >= 3) {
                cacheDisabled = true;
                Log.w(TAG, "连续 3 次固化失败，关闭缓存模式");
            }
        } finally {
            idxLock.writeLock().unlock();
        }

        checkAndEvict();
    }

    private void savePartialBlock(int blockIdx, long saved, File tmpFile) {
        idxLock.writeLock().lock();
        try {
            JSONObject meta = getBlockMeta(blockIdx);
            if (meta == null) {
                meta = new JSONObject();
                meta.put("idx", blockIdx);
                ensureBlockExists(blockIdx);
            }
            meta.put("cached", false);
            meta.put("saved", saved);
            meta.put("ts", System.currentTimeMillis());
            blocks.set(blockIdx, meta);
            saveIndex();
        } finally {
            idxLock.writeLock().unlock();
        }
    }

    private byte[] readBlockFromDisk(int blockIdx) {
        idxLock.readLock().lock();
        try {
            JSONObject meta = getBlockMeta(blockIdx);
            if (meta == null || !meta.getBooleanValue("cached")) return null;

            long offset = meta.getLongValue("offset");
            long size = meta.getLongValue("size");
            String chk = meta.getString("chk");

            File binFile = new File(binPath);
            if (!binFile.exists()) return null;

            try (RandomAccessFile raf = new RandomAccessFile(binFile, "r")) {
                byte[] data = new byte[(int) size];
                raf.seek(offset);
                raf.readFully(data);

                if (chk != null && !chk.isEmpty()) {
                    String actual = md5Hex(data);
                    if (!chk.equals(actual)) {
                        Log.w(TAG, "块 " + blockIdx + " checksum 不匹配，标记失效");
                        markBlockInvalid(blockIdx);
                        return null;
                    }
                }
                return data;
            }
        } catch (IOException e) {
            Log.e(TAG, "读块失败", e);
            return null;
        } finally {
            idxLock.readLock().unlock();
        }
    }

    private byte[] readPartialFromDisk(int blockIdx, long saved) {
        File tmpFile = findTmpFile(blockIdx);
        if (tmpFile == null || !tmpFile.exists()) return null;
        try {
            return FileUtil.readBytes(tmpFile);
        } catch (Exception e) {
            return null;
        }
    }

    private File findTmpFile(int blockIdx) {
        File dir = new File(cacheDir);
        File[] files = dir.listFiles((d, name) -> name.startsWith(".tmp_" + blockIdx + "_"));
        if (files != null && files.length > 0) {
            return files[0];
        }
        return null;
    }

    private void triggerPrefetch(int startBlock) {
        for (int i = 0; i < PREFETCH_COUNT; i++) {
            int prefetchIdx = startBlock + i;
            if (isBlockCached(prefetchIdx)) continue;

            ReentrantLock lock = blockLocks.computeIfAbsent(prefetchIdx, k -> new ReentrantLock());
            if (!lock.tryLock()) continue;

            int finalIdx = prefetchIdx;
            prefetchPool.submit(() -> {
                try {
                    if (isBlockCached(finalIdx)) return;
                    long fetchStart = (long) finalIdx * BLOCK_SIZE;
                    if (totalLength > 0 && fetchStart >= totalLength) return;

                    Map<String, String> headers = new HashMap<>();
                    long fetchEnd = fetchStart + BLOCK_SIZE - 1;
                    if (totalLength > 0) fetchEnd = Math.min(fetchEnd, totalLength - 1);
                    headers.put("Range", "bytes=" + fetchStart + "-" + fetchEnd);
                    headers.put("Connection", "Keep-Alive");

                    Response response = OKHttpUtil.getResponse(url, userName, password, headers);
                    File tmpFile = new File(cacheDir + "/.tmp_" + finalIdx + "_" + System.currentTimeMillis());

                    long written = 0;
                    try (InputStream is = response.body().byteStream();
                         OutputStream os = FileUtil.getOutputStream(tmpFile)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = is.read(buf)) != -1) {
                            os.write(buf, 0, len);
                            written += len;
                        }
                    }
                    response.close();

                    if (written >= BLOCK_SIZE || (totalLength > 0 && fetchStart + written >= totalLength)) {
                        solidifyBlock(finalIdx, written, tmpFile);
                    } else if (written > 0) {
                        savePartialBlock(finalIdx, written, tmpFile);
                    }
                } catch (Exception ignored) {
                } finally {
                    lock.unlock();
                }
            });
        }
    }

    private boolean isBlockCached(int blockIdx) {
        idxLock.readLock().lock();
        try {
            JSONObject meta = getBlockMeta(blockIdx);
            return meta != null && meta.getBooleanValue("cached");
        } finally {
            idxLock.readLock().unlock();
        }
    }

    private byte[] getFromMemory(int blockIdx) {
        synchronized (lruLock) {
            return lruCache.get(blockIdx);
        }
    }

    private void addToMemory(int blockIdx, byte[] data) {
        synchronized (lruLock) {
            lruCache.put(blockIdx, data);
        }
    }

    private JSONObject getBlockMeta(int blockIdx) {
        if (blocks == null) return null;
        for (int i = 0; i < blocks.size(); i++) {
            JSONObject b = blocks.getJSONObject(i);
            if (b.getIntValue("idx") == blockIdx) return b;
        }
        return null;
    }

    private void ensureBlockExists(int blockIdx) {
        while (blocks.size() <= blockIdx) {
            JSONObject empty = new JSONObject();
            empty.put("idx", blocks.size());
            empty.put("cached", false);
            blocks.add(empty);
        }
    }

    private void markBlockInvalid(int blockIdx) {
        idxLock.writeLock().lock();
        try {
            JSONObject meta = getBlockMeta(blockIdx);
            if (meta != null) {
                meta.put("cached", false);
                meta.put("chk", "");
                saveIndex();
            }
        } finally {
            idxLock.writeLock().unlock();
        }
    }

    private boolean isEndOfFile(int blockIdx, long written) {
        if (totalLength <= 0) return false;
        long blockStart = (long) blockIdx * BLOCK_SIZE;
        return blockStart + written >= totalLength;
    }

    private void checkAndEvict() {
        if (totalCachedBytes <= MAX_TOTAL_CACHE) return;
        Log.w(TAG, "缓存超 2GB，启动淘汰");

        idxLock.writeLock().lock();
        try {
            long target = REDUCE_CACHE_TO;
            long now = System.currentTimeMillis();
            for (int i = 0; i < blocks.size() && totalCachedBytes > target; i++) {
                JSONObject meta = blocks.getJSONObject(i);
                if (meta == null || !meta.getBooleanValue("cached")) continue;
                Long ts = meta.getLong("ts");
                long age = now - (ts != null ? ts : 0);
                if (age > CACHE_EXPIRE_MILLS) {
                    meta.put("cached", false);
                    Long sz = meta.getLong("size");
                    totalCachedBytes -= sz != null ? sz : 0;
                }
            }
            saveIndex();
        } finally {
            idxLock.writeLock().unlock();
        }
    }

    private static void cleanupAll() {
        File base = new File(System.getProperty("java.io.tmpdir"), "stream_cache");
        if (!base.exists()) return;
        File[] dirs = base.listFiles(File::isDirectory);
        if (dirs == null) return;
        long now = System.currentTimeMillis();
        for (File dir : dirs) {
            try {
                File bin = new File(dir, "cache.bin");
                if (now - bin.lastModified() > CACHE_EXPIRE_MILLS + 3600_000L) {
                    FileUtil.del(dir);
                }
            } catch (Exception ignored) {}
        }
    }

    public boolean isCacheDisabled() {
        return cacheDisabled;
    }

    public void close() {
        closed = true;
    }

    public long getLastAccessTime() {
        return lastAccessTime;
    }

    private static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static class QueueInputStream extends InputStream {
        private final BlockingQueue<byte[]> queue;
        private byte[] current;
        private int pos;

        QueueInputStream(BlockingQueue<byte[]> queue) {
            this.queue = queue;
        }

        @Override
        public int read() throws IOException {
            if (current == null || pos >= current.length) {
                try {
                    current = queue.take();
                    pos = 0;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                if (current == null || current.length == 0) return -1;
            }
            return current[pos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (current == null || pos >= current.length) {
                try {
                    current = queue.take();
                    pos = 0;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                if (current == null || current.length == 0) return -1;
            }
            int available = current.length - pos;
            int toCopy = Math.min(len, available);
            System.arraycopy(current, pos, b, off, toCopy);
            pos += toCopy;
            return toCopy;
        }
    }

    private static void safeClose(InputStream is) {
        try { if (is != null) is.close(); } catch (Exception ignored) {}
    }
}
