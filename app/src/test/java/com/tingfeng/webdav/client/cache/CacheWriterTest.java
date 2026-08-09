package com.tingfeng.webdav.client.cache;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * CacheWriter 单元测试：原子落盘（.tmp → .cache）/ 三重防重 / 完成回调 / 关闭拒绝。
 */
public class CacheWriterTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String cacheDir;

    @Before
    public void setUp() {
        cacheDir = tempFolder.getRoot().getAbsolutePath();
    }

    @Test
    public void testWriteCreatesCacheFileAtomically() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);
        byte[] data = new byte[1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);

        writer.submit(0, data);
        awaitTrue(() -> new File(cacheDir, "0.cache").exists());

        File cacheFile = new File(cacheDir, "0.cache");
        assertEquals("文件大小应匹配", 1024, cacheFile.length());
        assertFalse("临时文件应已重命名消失", new File(cacheDir, "0.tmp").exists());
        writer.shutdown();
    }

    @Test
    public void testDuplicateSubmitWritesOnce() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);
        byte[] data = new byte[512];

        writer.submit(1, data);
        writer.submit(1, data);
        awaitTrue(() -> new File(cacheDir, "1.cache").exists());

        assertEquals("文件大小应为512", 512, new File(cacheDir, "1.cache").length());
        writer.shutdown();
    }

    @Test
    public void testExistingCacheFileSkipped() throws Exception {
        File existingFile = new File(cacheDir, "2.cache");
        assertTrue(existingFile.createNewFile());

        CacheWriter writer = new CacheWriter(cacheDir, null);
        writer.submit(2, new byte[256]);
        Thread.sleep(200);

        assertEquals("已有缓存文件不应被覆盖", 0, existingFile.length());
        writer.shutdown();
    }

    @Test
    public void testWriteCompletedCallbackNotifiesBlock() throws Exception {
        AtomicInteger notified = new AtomicInteger(-1);
        CacheWriter writer = new CacheWriter(cacheDir, notified::set);

        writer.submit(3, new byte[128]);
        awaitTrue(() -> new File(cacheDir, "3.cache").exists());

        assertEquals("完成回调应收到块索引 3", 3, notified.get());
        writer.shutdown();
    }

    @Test
    public void testShutdownRejectsNewSubmit() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);
        writer.shutdown();

        writer.submit(4, new byte[64]);
        Thread.sleep(200);

        assertFalse("关闭后不应创建缓存文件", new File(cacheDir, "4.cache").exists());
        assertTrue(writer.isShutdown());
    }

    @Test
    public void testPendingCountTracksInFlightWrites() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);

        assertEquals(0, writer.pendingCount());
        writer.submit(5, new byte[256]);
        assertTrue("提交后应有等待任务", writer.pendingCount() >= 1);

        awaitTrue(() -> writer.pendingCount() == 0 && new File(cacheDir, "5.cache").exists());
        writer.shutdown();
    }

    @Test
    public void testMultipleBlocksAllPersisted() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);

        for (int i = 0; i < 5; i++) {
            writer.submit(i, new byte[1024 * 1024]);
        }
        awaitTrue(() -> new File(cacheDir, "4.cache").exists());

        for (int i = 0; i < 5; i++) {
            File cacheFile = new File(cacheDir, i + ".cache");
            assertTrue("块 " + i + " 应已缓存", cacheFile.exists());
            assertEquals("块 " + i + " 大小应正确", 1024 * 1024, cacheFile.length());
        }
        writer.shutdown();
    }

    private static void awaitTrue(BooleanSupplier cond) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue("等待条件超时", cond.getAsBoolean());
    }
}
