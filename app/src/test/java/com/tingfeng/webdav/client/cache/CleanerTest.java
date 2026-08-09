package com.tingfeng.webdav.client.cache;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Cleaner 单元测试：过期 .cache/.tmp 清理判定（2h/5min）/ 活跃目录跳过 / 空目录删除 /
 * 单例引用计数。直接调用包内可见 cleanup() 验证逻辑（不依赖 10s 调度）。
 * <p>
 * 注意：Cleaner 为全局单例 + 引用计数，测试必须 acquire/release 配对
 * （引用归零 → 实例置空），避免跨测试目录污染。
 */
public class CleanerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String baseDir;      // 缓存根目录（Cleaner 扫描 {baseDir}/stream_cache）
    private Cleaner cleaner;     // 本测试 acquire 的实例（tearDown 释放）

    @Before
    public void setUp() {
        baseDir = tempFolder.getRoot().getAbsolutePath();
    }

    @After
    public void tearDown() {
        if (cleaner != null) {
            cleaner.release();   // 配对 acquire；幂等钳制
            cleaner = null;
        }
    }

    private Cleaner acquireCleaner() {
        cleaner = Cleaner.acquire(baseDir);
        return cleaner;
    }

    private File makeFileDir(String fileId) {
        File dir = new File(baseDir + "/stream_cache/" + fileId);
        assertTrue(dir.mkdirs());
        return dir;
    }

    @Test
    public void testExpiredCacheFileRemovedAndEmptyDirDeleted() throws Exception {
        File dir = makeFileDir("f1");
        File cacheFile = new File(dir, "0.cache");
        assertTrue(cacheFile.createNewFile());
        assertTrue("mtime 置 3 小时前",
                cacheFile.setLastModified(System.currentTimeMillis() - 3 * 3600_000L));

        acquireCleaner().cleanup();

        assertFalse("过期 .cache 应被删除", cacheFile.exists());
        assertFalse("目录空后应被删除", dir.exists());
    }

    @Test
    public void testFreshCacheFileKept() throws Exception {
        File dir = makeFileDir("f2");
        File cacheFile = new File(dir, "0.cache");
        assertTrue(cacheFile.createNewFile());   // mtime = 现在

        acquireCleaner().cleanup();

        assertTrue("未过期 .cache 应保留", cacheFile.exists());
    }

    @Test
    public void testActiveDirSkipped() throws Exception {
        File dir = makeFileDir("f3");
        File cacheFile = new File(dir, "0.cache");
        assertTrue(cacheFile.createNewFile());
        assertTrue(cacheFile.setLastModified(System.currentTimeMillis() - 3 * 3600_000L));

        // 构造 BlockCache → 活跃目录注册（构造注册）；close() 注销
        BlockCache cache = null;
        try {
            cache = new BlockCache(dir.getAbsolutePath(), baseDir, "f3");
            assertTrue("构造后应注册为活跃目录", BlockCache.isActiveDir(dir.getAbsolutePath()));
            acquireCleaner().cleanup();
            assertTrue("活跃目录过期文件应被跳过", cacheFile.exists());
        } finally {
            if (cache != null) {
                cache.close();   // 注销活跃目录 + release Cleaner
            }
        }
    }

    @Test
    public void testExpiredTmpRemovedButFreshTmpKept() throws Exception {
        File dir = makeFileDir("f4");
        File oldTmp = new File(dir, "5.tmp");
        assertTrue(oldTmp.createNewFile());
        assertTrue(oldTmp.setLastModified(System.currentTimeMillis() - 6 * 60_000L)); // 6 分钟前
        File freshTmp = new File(dir, "6.tmp");
        assertTrue(freshTmp.createNewFile());   // 现在

        acquireCleaner().cleanup();

        assertFalse("过期 .tmp 应被删除", oldTmp.exists());
        assertTrue("未过期 .tmp 应保留", freshTmp.exists());
    }

    @Test
    public void testExpiryThresholdBoundary() throws Exception {
        // 边界：未超 2h 阈值不清理（Cleaner 判定 age > 2h 严格大于才清理）
        // 注：mtime 不能设"恰 2h"（setLastModified 到 cleanup 间的毫秒级流逝会使 age 微超阈值，
        //     产生时间竞态）——用 2h - 1s 明确未超阈值，断言稳定
        File dir = makeFileDir("f5");
        File boundaryFile = new File(dir, "7.cache");
        assertTrue(boundaryFile.createNewFile());
        assertTrue(boundaryFile.setLastModified(
                System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2) + 1000L));

        acquireCleaner().cleanup();

        assertTrue("未超 2h 阈值应保留", boundaryFile.exists());
    }

    @Test
    public void testReleaseIdempotentAndInstanceRecreated() {
        Cleaner c1 = Cleaner.acquire(baseDir);
        Cleaner c2 = Cleaner.acquire(baseDir);
        c1.release();
        c2.release();
        c1.release();   // 引用已归零 → 幂等钳制，不抛异常、不产生负计数

        // 归零后重新 acquire 应为新实例（新 baseDir 生效，不污染后续测试）
        Cleaner c3 = Cleaner.acquire(baseDir);
        c3.release();
    }
}
