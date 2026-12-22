package com.tingfeng.webdav.client.cache;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话级块缓存（同步实现）——每播放会话 1 实例，与单流线程模型匹配：
 * 读写在流处理线程同步执行，无线程池/异步队列/信号量，避免并发竞态与队列积压。
 * <p>
 * 文件格式（防旧版本/损坏缓存投毒）：
 * <pre>
 *   32 字节头部: magic(int) version(int) totalLength(long) blockIndex(long) blockSize(int) reserved(int)
 *   随后为块数据（1MB；文件最后一块按实际大小）
 * </pre>
 * 头部包含文件总长与块索引，{@link #initialize(long)} 按头部 + 期望长度校验磁盘缓存，
 * 不匹配的旧/损坏文件（含旧版无头部格式）直接删除，避免错误数据被复用。
 * <p>
 * 生命周期：构造注册活跃目录（Cleaner 跳过），close 注销并释放 Cleaner 引用计数。
 */
public class BlockCache {

    /** 块大小：1MB */
    public static final long BLOCK_SIZE = 1024L * 1024L;

    private static final String TAG = "BlockCache";

    /** 缓存文件魔数（"WDB2"） */
    private static final int MAGIC = 0x57444232;
    private static final int VERSION = 1;
    /** 文件头固定长度：magic(4)+version(4)+totalLength(8)+blockIndex(8)+blockSize(4)+reserved(4) */
    static final int HEADER_SIZE = 32;

    /**
     * 活跃播放目录注册表（静态引用计数）：Cleaner 清理时跳过正在播放的目录，
     * 防止清理线程删除播放中缓存块（seek 恢复依赖这些块）。
     * key 统一为 File.getAbsolutePath()；构造 +1，close -1，计数归零移除。
     */
    private static final Map<String, Integer> ACTIVE_DIRS = new ConcurrentHashMap<>();

    private final String cacheDir;
    private final String fileId;

    /** 已通过校验的块索引（initialize 扫描 + 同步写入后更新；单流线程读写，无并发写竞争） */
    private final Set<Integer> cachedBlocks = ConcurrentHashMap.newKeySet();

    /** 当前文件总长度（initialize 设置；未知为 -1） */
    private volatile long totalLength = -1;
    private volatile boolean initialized;
    private volatile boolean closed;

    /** 写块/初始化/关闭互斥（流线程写块可能被播放池线程 close 并发触发） */
    private final Object ioLock = new Object();

    private final Cleaner cleaner;

    /**
     * @param cacheDir     本文件缓存目录（{baseCacheDir}/stream_cache/{fileId}）
     * @param baseCacheDir 缓存根目录（stream_cache 的父目录，Cleaner 扫描根）
     * @param fileId       文件唯一标识（含版本信息，日志标识用）
     */
    public BlockCache(String cacheDir, String baseCacheDir, String fileId) {
        this.cacheDir = cacheDir;
        this.fileId = fileId;
        File dir = new File(cacheDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        // 活跃目录注册必须先于 Cleaner 定时任务（10s 周期）首次扫描
        ACTIVE_DIRS.merge(dir.getAbsolutePath(), 1, Integer::sum);
        this.cleaner = Cleaner.acquire(baseCacheDir);
        Log.i(TAG, "BlockCache 初始化: fileId=" + fileId + ", cacheDir=" + cacheDir);
    }

    /**
     * 总长度探测成功后调用：按头部 + 期望块长校验磁盘缓存并重建索引。
     * 头部总长度/块索引/长度不匹配的文件直接删除（旧版无头部缓存、损坏或文件已变更的残留）。
     * 幂等：同一 totalLength 只扫描一次。
     *
     * @param totalLength 文件总长度（>0 才启用缓存）
     */
    public void initialize(long totalLength) {
        synchronized (ioLock) {
            if (closed) return;
            if (initialized && this.totalLength == totalLength) return;
            cachedBlocks.clear();
            if (totalLength <= 0) {
                this.totalLength = totalLength;
                this.initialized = true;
                return;
            }

            File dir = new File(cacheDir);
            File[] files = dir.listFiles();
            if (files == null) {
                // 目录暂不可读（被删/IO 异常）：按空索引继续（本次会话写入仍经 writeBlock 更新内存索引）
                Log.w(TAG, "缓存目录扫描为空/不可读, 按空索引继续: " + cacheDir);
                files = new File[0];
            }
            for (File f : files) {
                String name = f.getName();
                if (!name.endsWith(".cache")) continue;      // .tmp 由 Cleaner 兜底清理
                int blockIndex = parseBlockIndex(name);
                if (blockIndex < 0 || !isValidBlockFile(f, blockIndex, totalLength)) {
                    // 无效/旧版/损坏缓存：删除，防被当作命中数据
                    if (f.exists() && !f.delete()) {
                        Log.w(TAG, "删除无效缓存失败: " + f);
                    }
                    continue;
                }
                cachedBlocks.add(blockIndex);
            }
            this.totalLength = totalLength;
            this.initialized = true;
            Log.i(TAG, "磁盘索引校验完成: totalLength=" + totalLength
                    + ", 有效块=" + cachedBlocks.size());
        }
    }

    /** 块是否已缓存（仅内存索引，O(1)；文件实际校验在 openBlock） */
    public boolean isCached(int blockIndex) {
        return !closed && cachedBlocks.contains(blockIndex);
    }

    /**
     * 打开已缓存块的文件流（定位到块内 offset 之后；调用方读满剩余块长度）。
     * 文件不存在/头部损坏/长度不符 → 失效索引并返回 null（调用方降级网络）。
     *
     * @param blockIndex     块索引
     * @param offsetInBlock  块内偏移（0 <= offset <= blockSize）
     * @return 定位好的输入流；缓存不可用返回 null
     */
    public InputStream openBlock(int blockIndex, int offsetInBlock) {
        if (closed || !cachedBlocks.contains(blockIndex)) return null;
        long total = totalLength;
        long expected = expectedBlockSize(blockIndex, total);
        if (expected <= 0 || offsetInBlock < 0 || offsetInBlock > expected) {
            invalidateBlock(blockIndex);
            return null;
        }
        File file = blockFile(blockIndex);
        if (!isValidBlockFile(file, blockIndex, total)) {
            invalidateBlock(blockIndex);
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            long targetPos = HEADER_SIZE + offsetInBlock;
            long skipped = 0;
            while (skipped < targetPos) {
                long n = in.skip(targetPos - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            if (skipped < targetPos) {
                in.close();
                invalidateBlock(blockIndex);
                return null;
            }
            return in;
        } catch (IOException e) {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
            Log.w(TAG, "打开缓存块失败, 降级网络: block=" + blockIndex, e);
            invalidateBlock(blockIndex);
            return null;
        }
    }

    /**
     * 同步写入完整块（tmp → 原子重命名 .cache，单流线程调用）。
     * 长度必须精确等于期望块大小（整块 1MB 或文件末块实际大小），否则丢弃不落盘。
     *
     * @param blockIndex 块索引
     * @param data       块数据缓冲（至少 length 字节有效）
     * @param length     有效数据长度
     */
    public void writeBlock(int blockIndex, byte[] data, int length) {
        synchronized (ioLock) {
            if (closed) return;
            long total = totalLength;
            long expected = expectedBlockSize(blockIndex, total);
            if (expected <= 0 || length != expected || data == null || data.length < length) {
                Log.w(TAG, "丢弃非法缓存块: block=" + blockIndex + ", len=" + length
                        + ", expected=" + expected);
                return;
            }
            if (cachedBlocks.contains(blockIndex)) return;

            File dir = new File(cacheDir);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "创建缓存目录失败: " + cacheDir);
                return;
            }
            File cacheFile = blockFile(blockIndex);
            File tmpFile = new File(cacheDir, blockIndex + ".tmp");
            try {
                try (DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(new FileOutputStream(tmpFile)))) {
                    out.writeInt(MAGIC);
                    out.writeInt(VERSION);
                    out.writeLong(total);
                    out.writeLong(blockIndex);
                    out.writeInt((int) expected);
                    out.writeInt(0);
                    out.write(data, 0, length);
                    out.flush();
                }
                if (cacheFile.exists() && !cacheFile.delete()) {
                    Log.w(TAG, "删除旧缓存块失败: block=" + blockIndex);
                    tmpFile.delete();
                    return;
                }
                if (!tmpFile.renameTo(cacheFile)) {
                    Log.e(TAG, "重命名失败: " + tmpFile + " → " + cacheFile);
                    tmpFile.delete();
                    return;
                }
                cachedBlocks.add(blockIndex);
                Log.d(TAG, "缓存块完成: block=" + blockIndex + ", size=" + length);
            } catch (IOException e) {
                Log.e(TAG, "缓存块写入失败: block=" + blockIndex, e);
                if (tmpFile.exists()) tmpFile.delete();
            }
        }
    }

    /** 移除块索引并删除缓存文件（幽灵索引/读取异常时同步文件与索引） */
    public void invalidateBlock(int blockIndex) {
        synchronized (ioLock) {
            cachedBlocks.remove(blockIndex);
            File f = blockFile(blockIndex);
            if (f.exists() && !f.delete()) {
                Log.w(TAG, "删除失效缓存块失败: " + f);
            }
        }
    }

    /**
     * 关闭会话级缓存：注销活跃目录 + 释放清理任务引用计数。幂等。
     * 无异步写入线程，无需等待落盘（块写入均为同步完成）。
     */
    public void close() {
        synchronized (ioLock) {
            if (closed) return;
            closed = true;
            cachedBlocks.clear();
            ACTIVE_DIRS.computeIfPresent(new File(cacheDir).getAbsolutePath(),
                    (k, v) -> (v == null || v <= 1) ? null : v - 1);
            cleaner.release();
            Log.i(TAG, "BlockCache 关闭: fileId=" + fileId);
        }
    }

    /** 目录是否为活跃播放目录（Cleaner 清理时调用：活跃目录整体跳过） */
    public static boolean isActiveDir(String dirPath) {
        Integer count = ACTIVE_DIRS.get(dirPath);
        return count != null && count > 0;
    }

    /**
     * 期望块数据长度（不含文件头）：普通块 1MB，末块按文件实际剩余大小。
     * blockIndex 非法/超出总长返回 -1。
     */
    static long expectedBlockSize(int blockIndex, long totalLength) {
        if (blockIndex < 0 || totalLength <= 0) return -1;
        long blockStart = (long) blockIndex * BLOCK_SIZE;
        if (blockStart < 0 || blockStart >= totalLength) return -1;
        return Math.min(BLOCK_SIZE, totalLength - blockStart);
    }

    /** 校验缓存文件：长度 == 头部 + 期望块长，且头部字段全部匹配 */
    static boolean isValidBlockFile(File file, int blockIndex, long totalLength) {
        if (file == null || !file.isFile()) return false;
        long expected = expectedBlockSize(blockIndex, totalLength);
        if (expected <= 0) return false;
        if (file.length() != HEADER_SIZE + expected) return false;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(file)))) {
            int magic = in.readInt();
            int version = in.readInt();
            long total = in.readLong();
            long idx = in.readLong();
            int blockSize = in.readInt();
            in.readInt();   // reserved
            return magic == MAGIC && version == VERSION
                    && total == totalLength && idx == blockIndex && blockSize == expected;
        } catch (IOException e) {
            return false;
        }
    }

    private File blockFile(int blockIndex) {
        return new File(cacheDir, blockIndex + ".cache");
    }

    /** 解析 "{blockIndex}.cache" 的块号；非法返回 -1 */
    private static int parseBlockIndex(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0) return -1;
        try {
            int idx = Integer.parseInt(fileName.substring(0, dot));
            return idx >= 0 ? idx : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
