package com.tingfeng.webdav.client.cache;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.*;

/**
 * CacheWriter & Segment 单元测试（SS-4 迁移：旧 AsyncCacheWriter/ReadSegment 已删除，
 * 测试语义等价迁移至新类；更完整覆盖见 CacheWriterTest/SegmentTest）。
 */
public class BlockCacheManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String cacheDir;

    @Before
    public void setUp() {
        cacheDir = tempFolder.getRoot().getAbsolutePath();
    }

    // ================================================================
    // CacheWriter 测试（迁移自旧 AsyncCacheWriter）
    // ================================================================

    @Test
    public void testWriteAndCacheFileExists() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);
        byte[] data = new byte[1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);

        writer.submit(0, data);
        Thread.sleep(200);

        File cacheFile = new File(cacheDir, "0.cache");
        assertTrue("缓存文件应存在", cacheFile.exists());
        assertEquals("文件大小应匹配", 1024, cacheFile.length());
        writer.shutdown();
    }

    @Test
    public void testDuplicateSubmit() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);
        byte[] data = new byte[512];

        writer.submit(1, data);
        writer.submit(1, data);
        Thread.sleep(200);

        File cacheFile = new File(cacheDir, "1.cache");
        assertTrue("缓存文件应存在", cacheFile.exists());
        assertEquals("文件大小应为512", 512, cacheFile.length());
        writer.shutdown();
    }

    @Test
    public void testExistingCacheFileSkipped() throws Exception {
        File existingFile = new File(cacheDir, "2.cache");
        assertTrue(existingFile.createNewFile());

        CacheWriter writer = new CacheWriter(cacheDir, null);
        byte[] data = new byte[256];

        writer.submit(2, data);
        Thread.sleep(200);

        assertEquals("已有缓存文件不应被覆盖", 0, existingFile.length());
        writer.shutdown();
    }

    @Test
    public void testMultipleBlocks() throws Exception {
        CacheWriter writer = new CacheWriter(cacheDir, null);

        for (int i = 0; i < 5; i++) {
            byte[] data = new byte[1024 * 1024];
            data[0] = (byte) i;
            writer.submit(i, data);
        }

        Thread.sleep(1000);

        for (int i = 0; i < 5; i++) {
            File cacheFile = new File(cacheDir, i + ".cache");
            assertTrue("块 " + i + " 应已缓存", cacheFile.exists());
            assertEquals("块 " + i + " 大小应正确", 1024 * 1024, cacheFile.length());
        }
        writer.shutdown();
    }

    // ================================================================
    // Segment 测试（迁移自旧 ReadSegment）
    // ================================================================

    @Test
    public void testReadSegmentBasic() {
        Segment seg = new Segment(Segment.Type.CACHED, 0, 1048576, 0);
        assertEquals(Segment.Type.CACHED, seg.getType());
        assertEquals(0, seg.getStart());
        assertEquals(1048576, seg.getEnd());
        assertEquals(1048576, seg.getLength());
        assertEquals(0, seg.getBlockIndex());
        assertTrue(seg.isCached());
    }

    @Test
    public void testReadSegmentNetwork() {
        Segment seg = new Segment(Segment.Type.NETWORK, 2097152, 4194304, 2);
        assertEquals(Segment.Type.NETWORK, seg.getType());
        assertEquals(4194304 - 2097152, seg.getLength());
        assertFalse(seg.isCached());
    }

    @Test
    public void testReadSegmentToString() {
        Segment seg = new Segment(Segment.Type.CACHED, 0, 1024, 0);
        String str = seg.toString();
        assertTrue(str.contains("CACHED"));
        assertTrue(str.contains("[0, 1024)"));
    }

    @Test
    public void testBlockBoundaryCalculation() {
        long blockSize = 1024 * 1024L;

        assertEquals(0, 0 / blockSize);
        assertEquals(4, (5 * 1024 * 1024L - 1) / blockSize);

        long start = 1_572_864L;
        long end = 8_912_896L;
        assertEquals(1, start / blockSize);
        assertEquals(8, end / blockSize);
    }
}
