package com.tingfeng.webdav.client.cache;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * BlockCache 单元测试：构造时磁盘索引重建（跨会话复用）/ 幽灵索引同步 / 异步落盘回调 /
 * 限流（3 许可 + 4s 超时放行）/ 活跃目录注册注销 / close 拒绝。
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

    // ═══════════════════════════════════════════════════════════════
    // 构造时磁盘索引重建（跨会话缓存复用）
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testDiskIndexRebuildAcrossSessions() throws Exception {
        // 预置上次会话写入的 .cache 文件（模拟跨会话复用）
        assertTrue(new File(fileCacheDir, "0.cache").createNewFile());
        assertTrue(new File(fileCacheDir, "1.cache").createNewFile());
        assertTrue(new File(fileCacheDir, "5.cache").createNewFile());

        createCache();

        assertTrue("块 0 应命中磁盘索引", cache.isCached(0));
        assertTrue("块 1 应命中磁盘索引", cache.isCached(1));
        assertTrue("块 5 应命中磁盘索引", cache.isCached(5));
        assertFalse("块 3 未缓存", cache.isCached(3));
    }

    @Test
    public void testDiskIndexRebuildIgnoresNonNumericAndTmp() throws Exception {
        assertTrue(new File(fileCacheDir, "abc.cache").createNewFile());
        assertTrue(new File(fileCacheDir, "3.tmp").createNewFile());

        createCache();

        assertFalse("非数字文件名不应建立索引", cache.isCached(-1));
        assertFalse("无数字块 3 索引（tmp 不算）", cache.isCached(3));
    }

    @Test
    public void testEmptyDirNoIndex() {
        createCache();
        assertFalse(cache.isCached(0));
    }

    // ═══════════════════════════════════════════════════════════════
    // 幽灵索引同步（onCacheMiss → removeBlock）
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testRemoveBlockSyncsGhostIndex() throws Exception {
        assertTrue(new File(fileCacheDir, "7.cache").createNewFile());
        createCache();
        assertTrue(cache.isCached(7));

        cache.removeBlock(7);   // CACHED 段打开失败 → 回调

        assertFalse("幽灵索引应被移除", cache.isCached(7));
    }

    // ═══════════════════════════════════════════════════════════════
    // 异步落盘 + 完成回调更新索引
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testSubmitWritePersistsAndUpdatesIndex() throws Exception {
        createCache();
        assertFalse(cache.isCached(9));

        byte[] data = new byte[1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);
        cache.submitWrite(9, data);

        awaitTrue(() -> new File(fileCacheDir, "9.cache").exists());
        File cacheFile = new File(fileCacheDir, "9.cache");
        assertEquals("落盘大小应匹配", 1024, cacheFile.length());
        assertFalse("无残留 .tmp", new File(fileCacheDir, "9.tmp").exists());
        assertTrue("写入完成回调应更新索引", cache.isCached(9));
    }

    @Test
    public void testSubmitWriteAfterCloseRejected() throws Exception {
        createCache();
        cache.close();   // writer.shutdown → 拒绝新提交
        cache.submitWrite(10, new byte[64]);
        Thread.sleep(200);

        assertFalse("close 后不应创建缓存文件", new File(fileCacheDir, "10.cache").exists());
        cache = null;   // 已 close，tearDown 跳过
    }

    // ═══════════════════════════════════════════════════════════════
    // 限流：3 许可 + 4s 超时放行（防御非硬约束）
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testGateLimitTimeoutFallsThrough() {
        createCache();

        assertTrue("前 3 个许可应立即获得", cache.tryAcquireGate());
        assertTrue(cache.tryAcquireGate());
        assertTrue(cache.tryAcquireGate());

        long start = System.currentTimeMillis();
        boolean acquired = cache.tryAcquireGate();   // 第 4 个 → 等待 4s 超时放行（false）
        long waited = System.currentTimeMillis() - start;

        assertFalse("超时未拿到许可", acquired);
        assertTrue("等待时间应接近 4s: " + waited, waited >= 3500);

        cache.releaseGate();
        assertTrue("释放后应重新拿到许可", cache.tryAcquireGate());
    }

    // ═══════════════════════════════════════════════════════════════
    // 活跃目录保护（构造注册 + close 注销）
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testActiveDirRegisterAndUnregister() {
        String absPath = new File(fileCacheDir).getAbsolutePath();
        assertFalse("构造前不应是活跃目录", BlockCache.isActiveDir(absPath));

        createCache();
        assertTrue("构造后应注册活跃目录", BlockCache.isActiveDir(absPath));

        cache.close();
        assertFalse("close 后应注销活跃目录", BlockCache.isActiveDir(absPath));
        cache = null;   // 已 close
    }

    private static void awaitTrue(BooleanSupplier cond) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue("等待条件超时", cond.getAsBoolean());
    }
}
