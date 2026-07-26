package com.tingfeng.webdav.client.cache;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

/**
 * BlockCacheManager 单元测试
 *
 * 覆盖场景：
 * - saveBlock/readBlock 基本读写
 * - 读取未缓存块 → null（降级友好）
 * - 多块读写
 * - 最后一块 < BLOCK_SIZE
 * - getBlockIndex / getBlockStart / getBlockSize
 * - isFullyAvailable
 * - BlockWriteBehind 异步写
 */
public class BlockCacheManagerTest {

    private static final long MB = 1024 * 1024L;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File cacheDir;
    private BlockCacheManager manager;

    @Before
    public void setUp() throws Exception {
        cacheDir = tempFolder.newFolder("cache");
        // 10MB 文件，10 个块
        manager = new BlockCacheManager(cacheDir.getAbsolutePath(), 10 * MB);
    }

    @After
    public void tearDown() {
        // 清理
    }

    // ---- 1. saveBlock + readBlock 基本读写 ----

    @Test
    public void saveBlock_then_readBlock_returnsSameData() throws IOException {
        byte[] data = new byte[(int) MB];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 256);
        }

        manager.saveBlock(0, data);
        byte[] readBack = manager.readBlock(0);

        assertArrayEquals(data, readBack);
    }

    @Test
    public void saveMultipleBlocks_canReadEach() throws IOException {
        byte[] block0 = new byte[(int) MB];
        byte[] block1 = new byte[(int) MB];
        for (int i = 0; i < MB; i++) {
            block0[i] = (byte) (i % 256);
            block1[i] = (byte) ((i + 128) % 256);
        }

        manager.saveBlock(0, block0);
        manager.saveBlock(1, block1);

        assertArrayEquals(block0, manager.readBlock(0));
        assertArrayEquals(block1, manager.readBlock(1));
    }

    // ---- 2. 读取未缓存的块 ----

    @Test
    public void readBlock_notCached_returnsNull() {
        assertNull(manager.readBlock(5));
    }

    // ---- 3. isFullyAvailable ----

    @Test
    public void isFullyAvailable_notCached_returnsFalse() {
        assertFalse(manager.isFullyAvailable(0));
    }

    @Test
    public void isFullyAvailable_cached_returnsTrue() throws IOException {
        byte[] data = new byte[(int) MB];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 256);
        }
        manager.saveBlock(0, data);
        assertTrue(manager.isFullyAvailable(0));
    }

    @Test
    public void isFullyAvailable_afterDelete_returnsFalse() throws IOException {
        byte[] data = new byte[(int) MB];
        manager.saveBlock(0, data);
        // 手动删除文件，模拟外部删除
        File blockFile = new File(cacheDir, "0");
        assertTrue(blockFile.delete());
        assertFalse(manager.isFullyAvailable(0));
    }

    // ---- 4. getBlockIndex / getBlockStart / getBlockSize ----

    @Test
    public void getBlockIndex_computesCorrectly() {
        assertEquals(0, manager.getBlockIndex(0));
        assertEquals(0, manager.getBlockIndex(MB - 1));
        assertEquals(1, manager.getBlockIndex(MB));
        assertEquals(2, manager.getBlockIndex(2 * MB + 100));
    }

    @Test
    public void getBlockStart_computesCorrectly() {
        assertEquals(0, manager.getBlockStart(0));
        assertEquals(MB, manager.getBlockStart(1));
        assertEquals(5 * MB, manager.getBlockStart(5));
    }

    @Test
    public void getBlockSize_regularBlock_returnsBlockSize() {
        assertEquals(MB, manager.getBlockSize(0));
        assertEquals(MB, manager.getBlockSize(5));
    }

    @Test
    public void getBlockSize_lastBlock_returnsRemainingSize() {
        assertEquals(MB, manager.getBlockSize(9));
    }

    @Test
    public void getBlockSize_smallLastBlock() {
        BlockCacheManager smallLast = new BlockCacheManager(
                cacheDir.getAbsolutePath(), 10 * MB + 100 * 1024);
        assertEquals(100 * 1024, smallLast.getBlockSize(10));
    }

    // ---- 5. saveBlock + readBlock ----

    @Test
    public void saveBlock_then_readBlock_withSameManager_returnsData() throws IOException {
        byte[] data = new byte[(int) MB];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 256);
        }
        manager.saveBlock(0, data);
        byte[] readBack = manager.readBlock(0);
        assertArrayEquals(data, readBack);
    }

    @Test
    public void saveBlock_registersLocationAndMarksCached() throws IOException {
        byte[] data = new byte[(int) MB];
        manager.saveBlock(0, data);

        assertTrue(manager.isFullyAvailable(0));
    }

    // ---- 6. BlockCacheManager 边界：空文件 ----

    @Test
    public void zeroLengthFile_hasZeroBlockCount() {
        BlockCacheManager empty = new BlockCacheManager(
                cacheDir.getAbsolutePath(), 0);
        assertEquals(0, empty.getBlockCount());
    }

    // ---- 7. stress: 多次 save + read 验证一致性 ----

    @Test
    public void multipleSaveAndRead_consistent() throws IOException {
        byte[][] blocks = new byte[3][];
        for (int i = 0; i < 3; i++) {
            blocks[i] = new byte[(int) MB];
            for (int j = 0; j < blocks[i].length; j++) {
                blocks[i][j] = (byte) ((i * 256 + j) % 256);
            }
            manager.saveBlock(i, blocks[i]);
        }
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(blocks[i], manager.readBlock(i));
        }
    }

    // ---- 8. 500K 文件（流式播放 <1M，单块） ----

    @Test
    public void getBlockCount_500KB_returnsOneBlock() {
        BlockCacheManager small = new BlockCacheManager(
                cacheDir.getAbsolutePath(), 500 * 1024);
        assertEquals(1, small.getBlockCount());
    }

    @Test
    public void getBlockSize_500KB_lastBlockReturnsExactSize() {
        BlockCacheManager small = new BlockCacheManager(
                cacheDir.getAbsolutePath(), 500 * 1024);
        assertEquals(500 * 1024, small.getBlockSize(0));
    }

    @Test
    public void getBlockIndex_500KB_returnsZeroForAll() {
        BlockCacheManager small = new BlockCacheManager(
                cacheDir.getAbsolutePath(), 500 * 1024);
        assertEquals(0, small.getBlockIndex(0));
        assertEquals(0, small.getBlockIndex(250 * 1024));
        assertEquals(0, small.getBlockIndex(499 * 1024));
    }

    // ---- 9. 2048MB 大文件（快进快退场景） ----

    @Test
    public void getBlockCount_2048MB_returns2048Blocks() {
        long total = 2048L * 1024 * 1024;
        BlockCacheManager large = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(2048, large.getBlockCount());
    }

    @Test
    public void getBlockSize_2048MB_lastBlockIsFullSize() {
        long total = 2048L * 1024 * 1024;
        BlockCacheManager large = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(MB, large.getBlockSize(0));
        assertEquals(MB, large.getBlockSize(1000));
        assertEquals(MB, large.getBlockSize(2047));
    }

    @Test
    public void getBlockIndex_2048MB_correctMapping() {
        long total = 2048L * 1024 * 1024;
        BlockCacheManager large = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(0, large.getBlockIndex(0));
        assertEquals(1, large.getBlockIndex(MB));
        assertEquals(2047, large.getBlockIndex(total - 1));
    }

    // ---- 10. 非 1M 整数倍文件（如 100M + 500K） ----

    @Test
    public void getBlockCount_nonAlignedFile_returnsCorrectCount() {
        long total = 100L * MB + 500 * 1024;
        BlockCacheManager mgr = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(101, mgr.getBlockCount());
    }

    @Test
    public void getBlockSize_nonAlignedFile_lastBlockIsSmall() {
        long total = 100L * MB + 500 * 1024;
        BlockCacheManager mgr = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(MB, mgr.getBlockSize(0));
        assertEquals(MB, mgr.getBlockSize(50));
        assertEquals(MB, mgr.getBlockSize(99));
        assertEquals(500 * 1024, mgr.getBlockSize(100));
    }

    @Test
    public void getBlockStart_nonAlignedFile_lastBlockStartCorrect() {
        long total = 100L * MB + 500 * 1024;
        BlockCacheManager mgr = new BlockCacheManager(
                cacheDir.getAbsolutePath(), total);
        assertEquals(100L * MB, mgr.getBlockStart(100));
    }

    // ---- 11. BlockWriteBehind 异步写 ----

    @Test
    public void writeBehind_submitWrite_cachesBlock() throws Exception {
        byte[] data = new byte[(int) MB];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 256);
        }

        manager.getWriteBehind().submitWrite(0, data);
        manager.getWriteBehind().awaitIdle();

        assertTrue(manager.isFullyAvailable(0));
        assertArrayEquals(data, manager.readBlock(0));
    }

    @Test
    public void writeBehind_dedupBlocks() throws Exception {
        byte[] data1 = new byte[(int) MB];
        byte[] data2 = new byte[(int) MB];
        for (int i = 0; i < data1.length; i++) {
            data1[i] = 1;
            data2[i] = 2;
        }

        // 提交同一块两次，去重机制使第一次被保留
        manager.getWriteBehind().submitWrite(0, data1);
        manager.getWriteBehind().submitWrite(0, data2);
        manager.getWriteBehind().awaitIdle();

        // 由于去重，只有第一次的写入生效（第二次被跳过）
        assertTrue(manager.isFullyAvailable(0));
        byte[] result = manager.readBlock(0);
        // 结果应为 data1（第一次提交的）
        assertArrayEquals(data1, result);
    }

    @Test
    public void writeBehind_shutdown_discardsPendingTasks() throws Exception {
        manager.getWriteBehind().shutdown();
        // shutdown 后提交应被静默拒绝
        byte[] data = new byte[(int) MB];
        manager.getWriteBehind().submitWrite(0, data);
        // 不应抛出异常，且块文件不应被写入
        assertFalse(manager.isFullyAvailable(0));
    }

    // ---- 12. getBlockIndex 边界 ----

    @Test
    public void getBlockIndex_exactBlockBoundary_mapsToNextBlock() {
        assertEquals(1, manager.getBlockIndex(MB));
    }

    @Test
    public void getBlockIndex_lastByteOfFile_mapsToLastBlock() {
        assertEquals(9, manager.getBlockIndex(10 * MB - 1));
    }
}
