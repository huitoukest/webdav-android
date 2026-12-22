package com.tingfeng.webdav.client.cache;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * BlockCache 单元测试（同步缓存实现）：
 * 同步写入/读回、头部+长度校验（旧版无头缓存/损坏/总长变化文件删除）、
 * 末块部分大小、失效删除、活跃目录引用计数、close 幂等拒绝写入。
 */
public class BlockCacheTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String baseDir;
    private String fileCacheDir;
    private BlockCache cache;

    @Before
    public void setUp() {
        baseDir = tempFolder.getRoot().getAbsolutePath();
        fileCacheDir = baseDir + "/stream_cache/file1";
        assertTrue(new File(fileCacheDir).mkdirs());
    }

    @After
    public void tearDown() {
        if (cache != null) {
            cache.close();
            cache = null;
        }
    }

    private BlockCache createCache() {
        cache = new BlockCache(fileCacheDir, baseDir, "file1");
        return cache;
    }

    private static byte[] pattern(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        return data;
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > max) break;
        }
        return out.toByteArray();
    }

    // ═══════════════════════════════════════════════════════════════
    // 同步写入 / 读回 / 跨会话索引重建
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testSynchronousWriteReadBackAndStableAcrossInstances() throws Exception {
        int total = (int) BlockCache.BLOCK_SIZE + 1024;   // 1MB + 末块 1024B
        byte[] block0 = pattern((int) BlockCache.BLOCK_SIZE, 1);
        byte[] block1 = pattern(1024, 2);

        createCache();
        cache.initialize(total);
        assertFalse(cache.isCached(0));
        cache.writeBlock(0, block0, block0.length);
        cache.writeBlock(1, block1, block1.length);

        // 同步写入：返回后文件已可见且索引已更新（无异步等待）
        assertTrue("写入返回即应命中索引", cache.isCached(0));
        assertTrue("末块同步落盘", new File(fileCacheDir, "1.cache").exists());
        assertFalse("无残留 .tmp", new File(fileCacheDir, "1.tmp").exists());

        // 同实例读回
        try (InputStream in = cache.openBlock(0, 0)) {
            assertNotNull(in);
            assertArrayEquals(block0, readAll(in, total));
        }
        try (InputStream in = cache.openBlock(1, 0)) {
            assertNotNull(in);
            assertArrayEquals(block1, readAll(in, total));
        }
        cache.close();

        // 新会话（新实例）按头部+长度校验重建索引，直接命中
        createCache().initialize(total);
        assertTrue("跨会话复用块0", cache.isCached(0));
        assertTrue("跨会话复用末块", cache.isCached(1));
        try (InputStream in = cache.openBlock(0, 100)) {
            assertNotNull(in);
            byte[] tail = readAll(in, total);
            assertArrayEquals(Arrays.copyOfRange(block0, 100, block0.length), tail);
        }
    }

    @Test
    public void testOpenBlockOffsetAndPartialLastBlock() throws Exception {
        int total = 500;     // 单末块 500B
        byte[] block = pattern(total, 3);
        createCache();
        cache.initialize(total);
        cache.writeBlock(0, block, total);

        try (InputStream in = cache.openBlock(0, 120)) {
            assertNotNull(in);
            assertArrayEquals(Arrays.copyOfRange(block, 120, total), readAll(in, total));
        }
        // 块内偏移超过块大小 → 失效并返回 null
        assertNull(cache.openBlock(0, total + 1));
        assertFalse("越界打开应失效索引", cache.isCached(0));
    }

    // ═══════════════════════════════════════════════════════════════
    // 校验：旧版无头缓存/损坏/长度不符/总长变化 → 删除不复用
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testLegacyHeaderlessCacheDeletedOnInitialize() throws Exception {
        // 旧实现写出的裸 1MB .cache（无头部）→ 必须删除而非当作命中（防错位/损坏数据复用）
        File legacy = new File(fileCacheDir, "0.cache");
        try (FileOutputStream out = new FileOutputStream(legacy)) {
            out.write(pattern((int) BlockCache.BLOCK_SIZE, 9));
        }

        createCache().initialize((int) BlockCache.BLOCK_SIZE * 2);

        assertFalse("旧版无头缓存文件应被删除", legacy.exists());
        assertFalse("旧版缓存不应建立索引", cache.isCached(0));
    }

    @Test
    public void testCorruptedHeaderOrTruncatedFileDeleted() throws Exception {
        int total = 2048;
        byte[] block0 = pattern(total, 4);
        createCache();
        cache.initialize(total);
        cache.writeBlock(0, block0, total);
        cache.close();

        // 篡改头部 magic
        File file = new File(fileCacheDir, "0.cache");
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(0);
            raf.writeInt(0x12345678);
        }

        createCache().initialize(total);
        assertFalse("头部损坏文件应删除", file.exists());
        assertFalse(cache.isCached(0));
    }

    @Test
    public void testTotalLengthChangeInvalidatesOldBlocks() throws Exception {
        int oldTotal = 2048;
        createCache();
        cache.initialize(oldTotal);
        cache.writeBlock(0, pattern(oldTotal, 5), oldTotal);
        cache.close();

        // 远端文件总长变化 → 旧缓存头部 totalLength 不匹配 → 全部删除
        createCache().initialize(oldTotal + 500);
        assertFalse("总长变化后旧缓存块应失效", cache.isCached(0));
        assertFalse(new File(fileCacheDir, "0.cache").exists());
    }

    @Test
    public void testZeroByteOrNonNumericFilesHandled() throws Exception {
        assertTrue(new File(fileCacheDir, "0.cache").createNewFile());       // 0 字节
        File nonNumeric = new File(fileCacheDir, "abc.cache");
        assertTrue(nonNumeric.createNewFile());

        createCache().initialize((int) BlockCache.BLOCK_SIZE);

        assertFalse("0 字节缓存应删除", new File(fileCacheDir, "0.cache").exists());
        assertFalse(new File(fileCacheDir, "1.cache").exists());
        // 非数字文件名不建立索引且被清理
        assertFalse(nonNumeric.exists());
    }

    // ═══════════════════════════════════════════════════════════════
    // 写入守卫 / 失效 / close
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testWriteRejectsWrongSizeAndUnknownTotal() throws Exception {
        createCache();
        // 未 initialize（total=-1）：拒绝任何写入
        cache.writeBlock(0, new byte[10], 10);
        assertFalse(cache.isCached(0));

        cache.initialize(2048);
        cache.writeBlock(0, new byte[100], 100);      // 应为 2048B 末块，长度不符
        assertFalse("长度不符块不得落盘", cache.isCached(0));
        assertFalse(new File(fileCacheDir, "0.cache").exists());
    }

    @Test
    public void testInvalidateBlockDeletesFile() throws Exception {
        int total = 128;
        createCache();
        cache.initialize(total);
        cache.writeBlock(0, pattern(total, 6), total);
        assertTrue(cache.isCached(0));

        cache.invalidateBlock(0);

        assertFalse(cache.isCached(0));
        assertFalse(new File(fileCacheDir, "0.cache").exists());
    }

    @Test
    public void testCloseRejectsWritesAndIsIdempotent() throws Exception {
        int total = 64;
        createCache().initialize(total);
        cache.close();
        cache.close();     // 幂等

        cache.writeBlock(0, new byte[total], total);
        assertFalse("close 后不得写入", new File(fileCacheDir, "0.cache").exists());
        assertFalse(cache.isCached(0));
        cache = null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 活跃目录引用计数
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testActiveDirRefCountAcrossOverlappingSessions() {
        String absPath = new File(fileCacheDir).getAbsolutePath();
        assertFalse(BlockCache.isActiveDir(absPath));

        BlockCache c1 = new BlockCache(fileCacheDir, baseDir, "file1");
        BlockCache c2 = new BlockCache(fileCacheDir, baseDir, "file1");
        assertTrue(BlockCache.isActiveDir(absPath));

        c1.close();
        assertTrue("仍有活跃会话时目录应保持保护", BlockCache.isActiveDir(absPath));
        c2.close();
        assertFalse("全部关闭后注销活跃目录", BlockCache.isActiveDir(absPath));
    }
}
