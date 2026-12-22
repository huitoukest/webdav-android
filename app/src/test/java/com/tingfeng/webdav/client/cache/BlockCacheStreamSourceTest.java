package com.tingfeng.webdav.client.cache;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.uil.HttpServer;
import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;
import com.tingfeng.webdav.client.uil.StreamingProxy;

import cn.hutool.http.server.SimpleServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * BlockCacheStreamSource 端到端单元测试（真实 OkHttp + 本地模拟 WebDAV，无 Android 依赖）：
 * 覆盖视频拖动核心场景：整段读取/同步落盘、跨会话缓存命中、块内 seek 对齐缓存、
 * 随机 seek 压力、200 忽略 Range 对齐、上游截断/提前 EOF 断点续传、503 打开重试、
 * 缓存丢失/损坏降级网络、total 未知直连 Range、416 越界。
 */
public class BlockCacheStreamSourceTest {

    private static final int MB = 1024 * 1024;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String baseDir;
    private String fileId;
    private MockWebDavServer server;
    private SimpleServer proxyServer;
    private final List<BlockCacheStreamSource> sources = new ArrayList<>();

    @Before
    public void setUp() {
        baseDir = tempFolder.getRoot().getAbsolutePath();
        fileId = "file1";
    }

    @After
    public void tearDown() {
        for (BlockCacheStreamSource s : sources) {
            try { s.close(); } catch (Exception ignored) {}
        }
        sources.clear();
        if (server != null) {
            server.close();
            server = null;
        }
        if (proxyServer != null) {
            try { proxyServer.getRawServer().stop(0); } catch (Exception ignored) {}
            proxyServer = null;
        }
    }

    private BlockCacheStreamSource newSource() {
        BlockCacheStreamSource s = new BlockCacheStreamSource(
                baseDir, fileId, server.url(), "user", "pass");
        sources.add(s);
        return s;
    }

    private String cacheDir() {
        return baseDir + "/stream_cache/" + fileId;
    }

    private boolean hasCacheBlock(int idx) {
        return new File(cacheDir(), idx + ".cache").isFile();
    }

    private boolean hasTmp() {
        File[] files = new File(cacheDir()).listFiles((d, n) -> n.endsWith(".tmp"));
        return files != null && files.length > 0;
    }

    // ═══════════════════════════════════════════════════════════════
    // 整段读取 + 同步落盘 + 跨会话缓存命中
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testSequentialFullReadCachesSynchronouslyAndReusesAcrossSessions() throws Exception {
        byte[] data = randomData(2 * MB + 12345);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue("HEAD 探测应成功", src.ensureTotalLength());
        assertEquals(data.length, src.getTotalLength());
        server.clearRequests();

        byte[] out = readRange(src, 0, null);
        assertArrayEquals(data, out);
        // 一次连续 run 拉取（<8MB），且完整块 0/1 与末块 2 均在读取过程中同步落盘
        assertEquals(1, server.rangeRequests.size());
        assertEquals("bytes=0-" + (data.length - 1), server.rangeRequests.get(0));
        assertTrue("block0 应同步落盘", hasCacheBlock(0));
        assertTrue("block1 应同步落盘", hasCacheBlock(1));
        assertTrue("末块 block2 应同步落盘", hasCacheBlock(2));
        assertFalse("无残留 tmp", hasTmp());

        // 新会话（重建 BlockCache 校验磁盘索引）：命中缓存不应再发数据 Range 请求
        BlockCacheStreamSource src2 = newSource();
        assertTrue(src2.ensureTotalLength());
        server.clearRequests();
        byte[] slice = readRange(src2, MB + 100L, MB + 5000L);
        assertArrayEquals(Arrays.copyOfRange(data, MB + 100, MB + 5001), slice);
        assertTrue("全缓存命中应零网络 Range 请求, 实际=" + server.rangeRequests,
                server.rangeRequests.isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 块内 seek：抓取对齐块起点，完整块落盘，后续块内命中
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testMidBlockSeekAlignsFetchToBlockStartAndCachesWholeBlock() throws Exception {
        byte[] data = randomData(3 * MB);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        long start = MB + 256 * 1024L;          // 块 1 中间
        long end = 2 * MB + 256 * 1024L;        // 块 2 中间（跨越完整块 1）
        byte[] out = readRange(src, start, end);
        assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), out);
        assertEquals(1, server.rangeRequests.size());
        String range = server.rangeRequests.get(0);
        // 请求起点对齐块 1 起点（1MB），前缀 256KB 仅用于完整块落盘
        assertTrue("Range 应对齐块起点: " + range,
                range.startsWith("bytes=" + MB + "-"));
        assertTrue("block1 应完整落盘（含 seek 前缀）", hasCacheBlock(1));
        assertFalse("不完整 block2 不应落盘", hasCacheBlock(2));

        // 再次块内 seek 命中 block1，零网络
        server.clearRequests();
        byte[] hit = readRange(src, MB + 400 * 1024L, MB + 600 * 1024L);
        assertArrayEquals(Arrays.copyOfRange(data, MB + 400 * 1024, MB + 600 * 1024 + 1), hit);
        assertTrue("块内再次 seek 应命中缓存: " + server.rangeRequests,
                server.rangeRequests.isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 随机 seek 压力（模拟播放器反复拖动）
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 60000)
    public void testRepeatedRandomSeeksReturnExactBytes() throws Exception {
        byte[] data = randomData(4 * MB + 5000);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());

        Random random = new Random(1234);
        for (int i = 0; i < 30; i++) {
            int start = random.nextInt(data.length);
            int maxLen = Math.min(data.length - start, 600 * 1024);
            int len = 1 + random.nextInt(Math.max(1, maxLen));
            byte[] out = readRange(src, start, (long) start + len - 1);
            assertArrayEquals("seek#" + i + " [" + start + "," + (start + len - 1) + "]",
                    Arrays.copyOfRange(data, start, start + len), out);
        }
        assertFalse("不应残留 tmp", hasTmp());
        // 第二次遍历同样范围应全部/大部分走缓存且数据一致（缓存不投毒）
        for (int i = 0; i < 10; i++) {
            int start = random.nextInt(data.length);
            int len = 1 + random.nextInt(Math.min(400 * 1024, data.length - start));
            byte[] out = readRange(src, start, (long) start + len - 1);
            assertArrayEquals(Arrays.copyOfRange(data, start, start + len), out);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 上游忽略 Range 返回 200：正确跳过前缀 + 不污染缓存
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testUpstream200IgnoringRangeAlignsDataAndCachesCorrectly() throws Exception {
        byte[] data = randomData(3 * MB + 100);
        server = new MockWebDavServer(data);
        server.ignoreRange = true;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());     // HEAD 返回 Content-Length
        server.clearRequests();

        long start = MB + 256 * 1024L;           // 1.25MB
        byte[] out = readRange(src, start, null);
        assertArrayEquals("200 全量响应必须跳过前缀对齐", Arrays.copyOfRange(data, (int) start, data.length), out);
        assertTrue("block1 应缓存", hasCacheBlock(1));
        assertTrue("block2 应缓存", hasCacheBlock(2));
        assertTrue("末块 block3 应缓存", hasCacheBlock(3));
        assertFalse("未请求的 block0 不应缓存", hasCacheBlock(0));

        // 缓存内容必须来自正确偏移（若按 0 起点误缓存，会读到错误字节）
        server.clearRequests();
        byte[] cached = readRange(src, MB + 10L, MB + 500L);
        assertArrayEquals(Arrays.copyOfRange(data, MB + 10, MB + 501), cached);
        assertTrue("应命中正确偏移缓存: " + server.rangeRequests, server.rangeRequests.isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 上游截断/提前 EOF：断点续传（含保留部分块累积）
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testTruncatedResponseWithDeclaredLengthResumesFromBreakpoint() throws Exception {
        byte[] data = randomData(4 * MB);
        server = new MockWebDavServer(data);
        server.maxBytesPerResponse = MB + MB / 2;   // 每次响应最多写 1.5MB 即断开
        server.truncateWithDeclaredLength = true;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());        // HEAD 不受影响
        server.clearRequests();

        byte[] out = readRange(src, 0, null);
        assertArrayEquals("截断后断点续传必须字节完整", data, out);
        // 4MB / 1.5MB → 3 次 Range（0, 1.5MB, 3MB）
        assertEquals("应从断点续传: " + server.rangeRequests, 3, server.rangeRequests.size());
        assertEquals("bytes=0-" + (data.length - 1), server.rangeRequests.get(0));
        assertTrue(server.rangeRequests.get(1).startsWith("bytes=" + (3 * MB / 2) + "-"));
        assertTrue(server.rangeRequests.get(2).startsWith("bytes=" + (3 * MB) + "-"));
        for (int i = 0; i < 4; i++) {
            assertTrue("续传后 block" + i + " 应完整落盘", hasCacheBlock(i));
        }
    }

    @Test(timeout = 30000)
    public void testFrequentSmallTruncationsResumeAcrossManyRequests() throws Exception {
        byte[] data = randomData(2 * MB);
        server = new MockWebDavServer(data);
        server.maxBytesPerResponse = 128 * 1024;    // 每响应仅 128KB → 2MB 需 16 段/15 次续传
        server.truncateWithDeclaredLength = true;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        byte[] out = readRange(src, 0, null);
        assertArrayEquals("高频短截断应逐段续传完整", data, out);
        assertTrue("应产生多段续传请求: " + server.rangeRequests.size(),
                server.rangeRequests.size() >= 16);
        assertTrue("block0 应落盘", hasCacheBlock(0));
        assertTrue("block1 应落盘", hasCacheBlock(1));
    }

    @Test(timeout = 30000)
    public void testCleanPrematureEofWithoutContentLengthDetectedAndResumed() throws Exception {
        byte[] data = randomData(2 * MB + 5000);
        server = new MockWebDavServer(data);
        server.maxBytesPerResponse = MB + 1000;     // 每次最多 1MB+1000（无 Content-Length，close 定界）
        server.truncateWithDeclaredLength = false;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        byte[] out = readRange(src, 0, null);
        assertArrayEquals("干净提前 EOF 也必须检测并续传(不得静默截断)", data, out);
        assertEquals("应检测 2 次提前 EOF 并续传: " + server.rangeRequests,
                3, server.rangeRequests.size());
        assertTrue(server.rangeRequests.get(1).startsWith("bytes=" + (MB + 1000) + "-"));
        assertTrue(server.rangeRequests.get(2).startsWith("bytes=" + (2 * MB + 2000) + "-"));
        for (int i = 0; i < 3; i++) {
            assertTrue("block" + i + " 应落盘", hasCacheBlock(i));
        }
    }

    @Test(timeout = 10000)
    public void testCancelStopsSourceAndRejectsNewOpen() throws Exception {
        byte[] data = randomData(1024);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());

        src.cancel();
        try {
            src.open(0, 100L);
            fail("取消后不得再打开新流");
        } catch (IOException expected) {
            // ok
        }
    }

    @Test(timeout = 10000)
    public void testEnsureTotalLengthNeverThrowsOnInvalidUrl() {
        BlockCacheStreamSource bad = new BlockCacheStreamSource(
                baseDir, "bad", "not-a-valid-url", "u", "p");
        sources.add(bad);
        assertFalse("非法 URL 探测应降级返回 false 而非抛异常", bad.ensureTotalLength());
        assertEquals(-1, bad.getTotalLength());
    }

    @Test(timeout = 20000)
    public void testCloseCancelsInFlightUpstreamReadAndUnblocksReader() throws Exception {
        byte[] data = randomData(4 * MB);
        server = new MockWebDavServer(data);
        server.stallAfterBytes = 64 * 1024;      // 写 64KB 后挂起（模拟慢上游/客户端已断开）
        server.stallAfterHeadersMs = 10000;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        InputStream in = src.open(0, null);
        try {
            assertTrue("首个字节应立即返回", in.read() >= 0);
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    byte[] buf = new byte[4096];
                    while (in.read(buf) != -1) {
                        // 消耗缓冲直到阻塞在上游挂起处
                    }
                } catch (Throwable t) {
                    err.set(t);
                }
            }, "stream-reader");
            reader.start();
            Thread.sleep(200);                   // 让 reader 阻塞在上游 read
            long t0 = System.currentTimeMillis();
            src.close();                         // 取消在途 Call，唤醒阻塞 read
            reader.join(3000);
            long elapsed = System.currentTimeMillis() - t0;
            assertFalse("close 必须唤醒阻塞中的上游读", reader.isAlive());
            assertNotNull("取消后在途读应以异常结束（而非静默 EOF 被误当正常完成）", err.get());
            assertTrue("取消应在 3s 内生效, 实际=" + elapsed + "ms", elapsed < 3000);
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    @Test(timeout = 20000)
    public void testSubBlockRequestFetchesOnlyRequestedBytesWithoutPrefixAmplification() throws Exception {
        byte[] data = randomData(2 * MB);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        long start = MB + MB / 2;             // 1.5MB（块 1 中间）
        long end = start + 64 * 1024 - 1;     // 请求终点仍在块 1 内 → 块无法完整落盘
        byte[] out = readRange(src, start, end);
        assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), out);
        assertEquals(1, server.rangeRequests.size());
        assertEquals("未覆盖到块尾的小请求应从 position 直拉，不应回拉块起点放大下载: "
                        + server.rangeRequests.get(0),
                "bytes=" + start + "-" + end, server.rangeRequests.get(0));
        assertFalse("不完整块不缓存", hasCacheBlock(1));
        assertFalse("无残留 tmp", hasTmp());
    }

    @Test(timeout = 20000)
    public void testCachedBlockTruncatedDuringReadFallsBackToNetwork() throws Exception {
        byte[] data = randomData(2 * MB);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        assertArrayEquals(Arrays.copyOfRange(data, 0, MB), readRange(src, 0, MB - 1L));
        assertTrue("预置 block0 应落盘", hasCacheBlock(0));
        server.clearRequests();

        InputStream in = src.open(0, MB - 1L);
        try {
            byte[] first = new byte[1024];
            int got = 0;
            while (got < first.length) {
                int n = in.read(first, got, first.length - got);
                if (n < 0) break;
                got += n;
            }
            assertEquals(1024, got);
            assertArrayEquals(Arrays.copyOfRange(data, 0, 1024), first);

            // 读取中途截短缓存文件（模拟外部清理/存储异常）→ 应失效并降级网络续读，不中断响应
            File cacheFile = new File(cacheDir(), "0.cache");
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(cacheFile, "rw")) {
                raf.setLength(BlockCache.HEADER_SIZE + 1024);
            }

            byte[] rest = readAll(in);
            assertArrayEquals("缓存中途失效后应从网络无缝补齐剩余字节",
                    Arrays.copyOfRange(data, 1024, MB), rest);
            assertTrue("网络补齐后应重新写入完整缓存块", hasCacheBlock(0));
            assertFalse("降级网络应发生上游 Range 请求", server.rangeRequests.isEmpty());
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    @Test(timeout = 20000)
    public void testContentRangeStartMismatchRejectedInsteadOfMisalignedCache() throws Exception {
        byte[] data = randomData(2 * MB);
        server = new MockWebDavServer(data);
        server.wrongContentRangeOffset = 1000;   // 206 响应起点晚于请求起点（错位）
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        try {
            readRange(src, 0, 1023L);
            fail("Content-Range 起点错位必须快速失败，不得按请求起点输出/缓存错位数据");
        } catch (IOException expected) {
            // ok
        }
        assertFalse("错位响应不得写入缓存", hasCacheBlock(0));
        assertFalse("无残留 tmp", hasTmp());
    }

    @Test(timeout = 20000)
    public void test206WithoutContentRangeRejectedInsteadOfBlindlyCaching() throws Exception {
        byte[] data = randomData(MB);
        server = new MockWebDavServer(data);
        server.omitContentRangeHeader = true;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        try {
            readRange(src, 0, 1023L);
            fail("206 缺少 Content-Range 必须视为协议错误，不得按请求起点盲目输出/缓存");
        } catch (IOException expected) {
            // ok
        }
        assertFalse("无对齐依据的响应不得写入缓存", hasCacheBlock(0));
        assertFalse("无残留 tmp", hasTmp());
    }

    @Test(timeout = 30000)
    public void testTransientOpenFailure503Retried() throws Exception {
        byte[] data = randomData(MB);
        server = new MockWebDavServer(data);
        server.failFirstRangeWith503 = 1;
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        server.clearRequests();

        byte[] out = readRange(src, 0, null);
        assertArrayEquals(data, out);
        assertEquals("503 后应重试一次: " + server.rangeRequests, 2, server.rangeRequests.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // 缓存缺失/损坏降级网络
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testDeletedOrCorruptedCacheBlockFallsBackToNetwork() throws Exception {
        byte[] data = randomData(2 * MB);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());
        // 先读满 block0 落盘
        assertArrayEquals(Arrays.copyOfRange(data, 0, MB), readRange(src, 0, MB - 1L));
        assertTrue(hasCacheBlock(0));

        // 模拟外部删除缓存块（BlockCache 内存索引仍有 0）→ openBlock 校验失败降级网络
        File block0 = new File(cacheDir(), "0.cache");
        assertTrue(block0.delete());
        server.clearRequests();

        byte[] out = readRange(src, 0, MB - 1L);
        assertArrayEquals("缓存被删后应无感降级网络并重建块", Arrays.copyOfRange(data, 0, MB), out);
        assertEquals(1, server.rangeRequests.size());
        assertTrue("网络重取后应重新落盘", hasCacheBlock(0));

        // 写出旧版无头缓存文件（错误内容）→ 新会话应删除并重新网络获取
        try (OutputStream os = new java.io.FileOutputStream(block0)) {
            os.write(new byte[MB]);              // 裸 1MB 旧格式
        }
        BlockCacheStreamSource src2 = newSource();
        assertTrue(src2.ensureTotalLength());    // initialize 校验并删除旧文件
        assertFalse("旧格式缓存应被删除", block0.exists());
        server.clearRequests();
        byte[] again = readRange(src2, 0, MB - 1L);
        assertArrayEquals(Arrays.copyOfRange(data, 0, MB), again);
        assertFalse("重新网络读取应发请求", server.rangeRequests.isEmpty());
        assertTrue("重新网络读取后应写新格式缓存", hasCacheBlock(0));
    }

    // ═══════════════════════════════════════════════════════════════
    // total 未知直连 Range（原 bug：忽略 start/end 返回全文件）
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testUnknownTotalDirectRangeHonorsStartAndEnd() throws Exception {
        byte[] data = randomData(MB + 500);
        server = new MockWebDavServer(data);
        server.supportHead = false;             // HEAD 405
        server.probeUnknownTotal = true;        // Range bytes=0-0 → Content-Range: bytes 0-0/* → 总长未知
        BlockCacheStreamSource src = newSource();
        assertFalse("双探失败应保持 total 未知", src.ensureTotalLength());
        assertEquals(-1, src.getTotalLength());
        server.clearRequests();

        // 未知 total 下闭区间 Range 必须透传精确切片，而非从 0 起始整文件
        long start = 100000L;
        long end = 100999L;
        byte[] out = readRange(src, start, end);
        assertArrayEquals("未知 total 的 CLOSED Range 必须返回对应偏移数据",
                Arrays.copyOfRange(data, (int) start, (int) end + 1), out);
        assertFalse("total 未知不应启用缓存", hasCacheBlock(0));

        // 未知 total 全量请求（open(0,null)）走 GET 全量
        byte[] full = readRange(src, 0, null);
        assertArrayEquals(data, full);
    }

    // ═══════════════════════════════════════════════════════════════
    // 请求区间裁剪 / 416
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testRangeClippingAnd416Boundaries() throws Exception {
        byte[] data = randomData(1024 * 1024 + 300);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        assertTrue(src.ensureTotalLength());

        // end 超出 total：裁剪到文件末尾
        byte[] tail = readRange(src, data.length - 10L, (long) data.length + 5000L);
        assertArrayEquals(Arrays.copyOfRange(data, data.length - 10, data.length), tail);

        // start == total → 416
        try {
            src.open(data.length, null);
            fail("expected RangeNotSatisfiableException");
        } catch (RangeNotSatisfiableException expected) {
            // ok
        }
        // end < start → 416
        try {
            src.open(100, 50L);
            fail("expected RangeNotSatisfiableException");
        } catch (RangeNotSatisfiableException expected) {
            // ok
        }
        // 负起点 → IOException
        try {
            src.open(-1, 10L);
            fail("expected IOException");
        } catch (IOException expected) {
            // ok
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 代理层（StreamingProxy）+ 真实缓存源端到端（HEAD/206/200/缓存命中）
    // ═══════════════════════════════════════════════════════════════

    @Test(timeout = 30000)
    public void testStreamingProxyIntegrationHeadSeekAndCachedHit() throws Exception {
        byte[] data = randomData(3 * MB + 500);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        proxyServer = new SimpleServer(new InetSocketAddress("127.0.0.1", 0));
        int port = proxyServer.getAddress().getPort();
        proxyServer.addAction("/proxy.mp4", (req, resp) -> {
            try {
                new StreamingProxy().handle(src, req.getHeaders().getFirst("Range"),
                        "proxy.mp4", req, resp);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        proxyServer.start();
        String proxyUrl = "http://127.0.0.1:" + port + "/proxy.mp4";

        // HEAD 仅回响应头：不发起上游 Range GET / 不写 body
        server.clearRequests();
        HttpURLConnection headConn = (HttpURLConnection) new URL(proxyUrl).openConnection();
        headConn.setRequestMethod("HEAD");
        headConn.setConnectTimeout(5000);
        headConn.setReadTimeout(5000);
        assertEquals(200, headConn.getResponseCode());
        headConn.disconnect();
        assertEquals("HEAD 不应触发上游 Range GET", 0, server.rangeRequests.size());

        // 拖动到块中间闭区间：206 + Content-Range/Content-Length 精确 + 数据对齐 + 完整块落盘
        long start = MB + 256 * 1024L;
        long end = 2 * MB + 256 * 1024L;
        HttpResult r1 = request(proxyUrl, "bytes=" + start + "-" + end);
        assertEquals(206, r1.status);
        assertEquals("bytes " + start + "-" + end + "/" + data.length, r1.contentRange);
        assertEquals(end - start + 1, r1.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), r1.body);
        assertTrue("跨越完整 block1 应落盘", hasCacheBlock(1));
        assertFalse("不完整 block2 不应落盘", hasCacheBlock(2));

        // 再次 seek 到 block1 内：直接命中缓存，零上游 Range 请求
        server.clearRequests();
        long hitStart = MB + 100;
        long hitEnd = MB + 5000;
        HttpResult r2 = request(proxyUrl, "bytes=" + hitStart + "-" + hitEnd);
        assertEquals(206, r2.status);
        assertEquals("bytes " + hitStart + "-" + hitEnd + "/" + data.length, r2.contentRange);
        assertEquals(hitEnd - hitStart + 1, r2.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, (int) hitStart, (int) hitEnd + 1), r2.body);
        assertTrue("缓存命中区间不应有上游 Range: " + server.rangeRequests,
                server.rangeRequests.isEmpty());

        // 无 Range 全量 200：混合缓存/网络读取后 Content-Length 与字节完全守恒
        HttpResult r3 = request(proxyUrl, null);
        assertEquals(200, r3.status);
        assertEquals(data.length, r3.contentLength);
        assertNull(r3.contentRange);
        assertArrayEquals(data, r3.body);
    }

    @Test(timeout = 20000)
    public void testNewSeekRequestPreemptsStalledActiveRequestOnSingleStreamWorker() throws Exception {
        byte[] data = randomData(3 * MB);
        server = new MockWebDavServer(data);
        server.stallAfterBytes = 64 * 1024;
        server.stallAfterHeadersMs = 10000;    // 旧请求上游挂起 10s，占住唯一 stream-worker
        BlockCacheStreamSource src = newSource();
        // 走生产 HttpServer（单 stream-worker 执行器 + 抢占调度），非测试自建多线程 SimpleServer
        HttpServerInfo<SimpleServer> info = HttpServer.startCachedServer(
                "127.0.0.1", "fileId", null, src, "video.mp4");
        SimpleServer prodServer = info.getServer();
        String url = info.getUrl();
        HttpURLConnection first = null;
        try {
            // 旧 Range 请求：收到首字节后保持连接不关闭；worker 随后阻塞在挂起的上游 read
            first = (HttpURLConnection) new URL(url).openConnection();
            first.setConnectTimeout(5000);
            first.setReadTimeout(15000);
            first.setRequestProperty("Range", "bytes=0-");
            assertEquals(206, first.getResponseCode());
            assertTrue("旧请求应收到首字节", first.getInputStream().read() >= 0);

            // 新 seek 请求（新连接，不先关闭旧连接）：必须抢占旧请求而非排队卡死
            long start = 2 * MB;
            long end = 2 * MB + 4095;
            long t0 = System.currentTimeMillis();
            HttpResult r = request(url, "bytes=" + start + "-" + end);
            long elapsed = System.currentTimeMillis() - t0;
            assertEquals(206, r.status);
            assertEquals("bytes " + start + "-" + end + "/" + data.length, r.contentRange);
            assertEquals(end - start + 1, r.contentLength);
            assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), r.body);
            assertTrue("新 seek 请求应快速抢占旧请求, 耗时=" + elapsed + "ms", elapsed < 3000);
        } finally {
            if (first != null) {
                try { first.disconnect(); } catch (Exception ignored) {}
            }
            try { prodServer.getRawServer().stop(0); } catch (Exception ignored) {}
        }
    }

    @Test(timeout = 20000)
    public void testNewSeekPreemptsSlowClientWriteOnSingleStreamWorker() throws Exception {
        byte[] data = randomData(8 * MB);
        server = new MockWebDavServer(data);
        BlockCacheStreamSource src = newSource();
        HttpServerInfo<SimpleServer> info = HttpServer.startCachedServer(
                "127.0.0.1", "fileId2", null, src, "video.mp4");
        SimpleServer prodServer = info.getServer();
        String url = info.getUrl();
        Socket slow = null;
        try {
            URL u = new URL(url);
            slow = new Socket("127.0.0.1", u.getPort());
            slow.setReceiveBufferSize(4096);
            String req = "GET " + u.getPath() + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Range: bytes=0-\r\n"
                    + "Connection: close\r\n\r\n";
            slow.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
            slow.getOutputStream().flush();
            // 仅读 1 字节后停止读取：旧请求最终阻塞在向慢客户端写 body（唯一 stream-worker 被占住）
            assertTrue("旧请求应产生响应数据", slow.getInputStream().read() >= 0);
            Thread.sleep(300);

            long start = 2 * MB;
            long end = 2 * MB + 4095;
            long t0 = System.currentTimeMillis();
            HttpResult r = request(url, "bytes=" + start + "-" + end);
            long elapsed = System.currentTimeMillis() - t0;
            assertEquals(206, r.status);
            assertEquals("bytes " + start + "-" + end + "/" + data.length, r.contentRange);
            assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), r.body);
            assertTrue("新请求应抢占被慢客户端写阻塞的旧请求, 耗时=" + elapsed + "ms",
                    elapsed < 3000);
        } finally {
            if (slow != null) {
                try { slow.close(); } catch (Exception ignored) {}
            }
            try { prodServer.getRawServer().stop(0); } catch (Exception ignored) {}
        }
    }

    @Test(timeout = 20000)
    public void testChunkedSlowClientPreemptionDoesNotDeadlockDispatcher() throws Exception {
        byte[] data = randomData(8 * MB);
        server = new MockWebDavServer(data);
        server.supportHead = false;
        server.probeUnknownTotal = true;       // 双探失败 → total 未知 → 200 chunked 分支
        BlockCacheStreamSource src = newSource();
        HttpServerInfo<SimpleServer> info = HttpServer.startCachedServer(
                "127.0.0.1", "fileId3", null, src, "video.mp4");
        SimpleServer prodServer = info.getServer();
        String url = info.getUrl();
        Socket slow = null;
        try {
            URL u = new URL(url);
            slow = new Socket("127.0.0.1", u.getPort());
            slow.setReceiveBufferSize(4096);
            String req = "GET " + u.getPath() + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Connection: close\r\n\r\n";
            slow.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
            slow.getOutputStream().flush();
            // 仅读 1 字节后不读：旧 chunked 响应写入阻塞（WriteStream monitor 被 worker 持有）
            assertTrue("旧 chunked 请求应产生数据", slow.getInputStream().read() >= 0);
            Thread.sleep(300);

            // 新 seek 请求：若 dispatcher 调 exchange.close() 会与 chunked 写互锁 → 此处必须快速返回
            long start = 2 * MB;
            long end = start + 4095;
            long t0 = System.currentTimeMillis();
            HttpResult r = request(url, "bytes=" + start + "-" + end);
            long elapsed = System.currentTimeMillis() - t0;
            assertEquals(206, r.status);
            assertEquals("bytes " + start + "-" + end + "/*", r.contentRange);
            assertEquals(end - start + 1, r.contentLength);
            assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), r.body);
            assertTrue("chunked 抢占用 interrupt 唤醒写阻塞, 不得互锁, 耗时=" + elapsed + "ms",
                    elapsed < 3000);
        } finally {
            if (slow != null) {
                try { slow.close(); } catch (Exception ignored) {}
            }
            try { prodServer.getRawServer().stop(0); } catch (Exception ignored) {}
        }
    }

    @Test(timeout = 20000)
    public void testRapidBackToBackSeeksLatestWinsOnSingleWorker() throws Exception {
        byte[] data = randomData(8 * MB);
        server = new MockWebDavServer(data);
        server.stallAfterBytes = 64 * 1024;
        server.stallAfterHeadersMs = 10000;    // 旧请求挂起占住唯一流线程
        BlockCacheStreamSource src = newSource();
        HttpServerInfo<SimpleServer> info = HttpServer.startCachedServer(
                "127.0.0.1", "fileId4", null, src, "video.mp4");
        SimpleServer prodServer = info.getServer();
        String url = info.getUrl();
        HttpURLConnection first = null;
        Thread r2Thread = null;
        try {
            first = (HttpURLConnection) new URL(url).openConnection();
            first.setConnectTimeout(5000);
            first.setReadTimeout(15000);
            first.setRequestProperty("Range", "bytes=0-");
            assertEquals(206, first.getResponseCode());
            assertTrue("旧请求应收到首字节", first.getInputStream().read() >= 0);

            // 连续快速发起 R2、R3（模拟拖动条快速拖动）：最新 R3 必须胜出并快速完成
            final String urlRef = url;
            final Throwable[] r2Err = new Throwable[1];
            r2Thread = new Thread(() -> {
                try {
                    request(urlRef, "bytes=" + (MB + 100) + "-" + (MB + 2047));
                } catch (Throwable t) {
                    r2Err[0] = t;
                }
            }, "rapid-seek-r2");
            r2Thread.setDaemon(true);
            r2Thread.start();
            Thread.sleep(20);

            long start = 2 * MB;
            long end = start + 2047;
            long t0 = System.currentTimeMillis();
            HttpResult r3 = request(url, "bytes=" + start + "-" + end);
            long elapsed = System.currentTimeMillis() - t0;
            assertEquals(206, r3.status);
            assertEquals("bytes " + start + "-" + end + "/" + data.length, r3.contentRange);
            assertArrayEquals(Arrays.copyOfRange(data, (int) start, (int) end + 1), r3.body);
            assertTrue("最新 seek 应快速完成（旧/排队请求不得阻塞）, 耗时=" + elapsed + "ms",
                    elapsed < 3000);

            r2Thread.join(5000);
            assertFalse("被抢占/过期的 R2 应快速结束而非挂起", r2Thread.isAlive());
        } finally {
            if (first != null) {
                try { first.disconnect(); } catch (Exception ignored) {}
            }
            if (r2Thread != null) {
                try { r2Thread.join(1000); } catch (InterruptedException ignored) {}
            }
            try { prodServer.getRawServer().stop(0); } catch (Exception ignored) {}
        }
    }

    private static HttpResult request(String url, String range) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(10000);
        if (range != null) {
            conn.setRequestProperty("Range", range);
        }
        int status = conn.getResponseCode();
        long contentLength = conn.getContentLengthLong();
        String contentRange = conn.getHeaderField("Content-Range");
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        byte[] body = in == null ? new byte[0] : readAll(in);
        if (in != null) in.close();
        conn.disconnect();
        return new HttpResult(status, contentLength, contentRange, body);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > 16 * 1024 * 1024) {
                fail("响应体异常膨胀");
            }
        }
        return out.toByteArray();
    }

    private static final class HttpResult {
        final int status;
        final long contentLength;
        final String contentRange;
        final byte[] body;

        HttpResult(int status, long contentLength, String contentRange, byte[] body) {
            this.status = status;
            this.contentLength = contentLength;
            this.contentRange = contentRange;
            this.body = body;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 测试辅助
    // ═══════════════════════════════════════════════════════════════

    private static byte[] readRange(BlockCacheStreamSource src, long start, Long end)
            throws IOException {
        try (InputStream in = src.open(start, end)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 16 * 1024 * 1024) {
                    fail("读取字节数异常膨胀");
                }
            }
            return out.toByteArray();
        }
    }

    private static byte[] randomData(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    /**
     * 原始 HTTP 模拟 WebDAV 服务器（单连接循环，Connection: close）：
     * 可控 Range 语义、HEAD 支持、200 忽略 Range、响应截断（带/不带 Content-Length）、503 注入。
     */
    private static final class MockWebDavServer implements Closeable {

        final byte[] data;
        final ServerSocket serverSocket;
        final Thread acceptThread;

        volatile boolean running = true;
        volatile boolean supportHead = true;
        volatile boolean ignoreRange = false;
        volatile boolean probeUnknownTotal = false;
        volatile long maxBytesPerResponse = -1;
        volatile boolean truncateWithDeclaredLength = true;
        volatile int failFirstRangeWith503 = 0;
        /** 故障注入：206 响应的 Content-Range 起点/数据整体后移，模拟错位响应 */
        volatile long wrongContentRangeOffset = 0;
        /** 故障注入：206 响应省略 Content-Range 头 */
        volatile boolean omitContentRangeHeader = false;
        /** 故障注入：写出前 N 字节后挂起（验证 close 取消唤醒） */
        volatile long stallAfterHeadersMs = 0;
        volatile int stallAfterBytes = 0;

        final List<String> rangeRequests =
                Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger totalRangeGetCount = new AtomicInteger();
        final Set<Socket> clientSockets = ConcurrentHashMap.newKeySet();

        MockWebDavServer(byte[] data) throws IOException {
            this.data = data;
            this.serverSocket = new ServerSocket(0, 16,
                    java.net.InetAddress.getByName("127.0.0.1"));
            this.acceptThread = new Thread(this::acceptLoop, "mock-webdav");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        String url() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort() + "/video.mp4";
        }

        void clearRequests() {
            rangeRequests.clear();
            totalRangeGetCount.set(0);
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket socket = serverSocket.accept();
                    clientSockets.add(socket);
                    // 每连接独立守护线程：支持并发上游请求（seek 抢占/取消测试需要旧请求挂起时接新请求）
                    Thread conn = new Thread(() -> {
                        try {
                            handle(socket);
                        } catch (IOException ignored) {
                            // 连接中断/关闭属测试注入场景
                        } finally {
                            clientSockets.remove(socket);
                            try { socket.close(); } catch (IOException ignored) {}
                        }
                    }, "mock-webdav-conn");
                    conn.setDaemon(true);
                    conn.start();
                } catch (IOException e) {
                    // 关闭阶段 serverSocket.close 抛出，退出循环
                }
            }
        }

        private void handle(Socket socket) throws IOException {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            String head = readRequestHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] reqLine = lines[0].split(" ");
            String method = reqLine[0];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(colon + 1).trim());
                }
            }
            OutputStream out = socket.getOutputStream();
            String range = headers.get("range");

            if ("HEAD".equalsIgnoreCase(method)) {
                if (supportHead) {
                    writeHead(out, 200, "OK",
                            "Content-Length: " + data.length,
                            "Accept-Ranges: bytes",
                            "Connection: close");
                } else {
                    writeHead(out, 405, "Method Not Allowed",
                            "Content-Length: 0", "Connection: close");
                }
                out.flush();
                return;
            }

            if (!"GET".equalsIgnoreCase(method)) {
                writeHead(out, 405, "Method Not Allowed",
                        "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }

            if (range == null) {
                writeFull200(out);
                return;
            }

            totalRangeGetCount.incrementAndGet();
            rangeRequests.add(range);

            if (probeUnknownTotal && range.trim().equalsIgnoreCase("bytes=0-0")) {
                writeHead(out, 206, "Partial Content",
                        "Content-Range: bytes 0-0/*",
                        "Content-Length: 1",
                        "Accept-Ranges: bytes",
                        "Connection: close");
                out.write(data[0]);
                out.flush();
                return;
            }

            if (failFirstRangeWith503 > 0) {
                failFirstRangeWith503--;
                writeHead(out, 503, "Service Unavailable",
                        "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }

            if (ignoreRange) {
                writeFull200(out);
                return;
            }

            // 解析 bytes=a-b / bytes=a-
            String r = range.trim().toLowerCase(Locale.ROOT);
            if (!r.startsWith("bytes=")) {
                writeHead(out, 400, "Bad Request", "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }
            String spec = r.substring(6);
            int dash = spec.indexOf('-');
            long start;
            long end;
            try {
                start = Long.parseLong(spec.substring(0, dash).trim());
                String endStr = spec.substring(dash + 1).trim();
                end = endStr.isEmpty() ? data.length - 1 : Long.parseLong(endStr);
            } catch (RuntimeException e) {
                writeHead(out, 400, "Bad Request", "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }
            if (wrongContentRangeOffset != 0) {
                start += wrongContentRangeOffset;
                end += wrongContentRangeOffset;
            }
            if (start < 0 || start >= data.length) {
                writeHead(out, 416, "Range Not Satisfiable",
                        "Content-Range: bytes */" + data.length,
                        "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }
            end = Math.min(end, data.length - 1);
            if (end < start) {
                writeHead(out, 416, "Range Not Satisfiable",
                        "Content-Range: bytes */" + data.length,
                        "Content-Length: 0", "Connection: close");
                out.flush();
                return;
            }
            long contentLength = end - start + 1;
            long writeLength = contentLength;
            boolean truncated = maxBytesPerResponse > 0
                    && contentLength > maxBytesPerResponse;
            if (truncated) {
                writeLength = maxBytesPerResponse;
            }
            if (truncated && !truncateWithDeclaredLength) {
                // 无 Content-Length、close 定界：客户端应在 EOF 发现 consumed < expected
                if (omitContentRangeHeader) {
                    writeHead(out, 206, "Partial Content",
                            "Accept-Ranges: bytes",
                            "Connection: close");
                } else {
                    writeHead(out, 206, "Partial Content",
                            "Content-Range: bytes " + start + "-" + end + "/" + data.length,
                            "Accept-Ranges: bytes",
                            "Connection: close");
                }
            } else {
                if (omitContentRangeHeader) {
                    writeHead(out, 206, "Partial Content",
                            "Content-Length: " + contentLength,
                            "Accept-Ranges: bytes",
                            "Connection: close");
                } else {
                    writeHead(out, 206, "Partial Content",
                            "Content-Range: bytes " + start + "-" + end + "/" + data.length,
                            "Content-Length: " + contentLength,
                            "Accept-Ranges: bytes",
                            "Connection: close");
                }
            }
            if (stallAfterHeadersMs > 0 && writeLength > 0) {
                int first = (int) Math.min(writeLength, stallAfterBytes > 0 ? stallAfterBytes : writeLength);
                if (first > 0) {
                    out.write(data, (int) start, first);
                }
                out.flush();
                if (first < writeLength) {
                    long deadline = System.currentTimeMillis() + stallAfterHeadersMs;
                    while (running && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (!running) return;
                    out.write(data, (int) start + first, (int) (writeLength - first));
                    out.flush();
                }
            } else {
                out.write(data, (int) start, (int) writeLength);
                out.flush();
            }
            // 截断模式：声明的 Content-Length 大于实际写出（socket 随 finally 关闭）
        }

        private void writeFull200(OutputStream out) throws IOException {
            writeHead(out, 200, "OK",
                    "Content-Length: " + data.length,
                    "Accept-Ranges: bytes",
                    "Connection: close");
            out.write(data);
            out.flush();
        }

        private static void writeHead(OutputStream out, int code, String reason,
                                      String... headerLines) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
            for (String h : headerLines) {
                sb.append(h).append("\r\n");
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        }

        private static String readRequestHead(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                buf.write(b);
                int size = buf.size();
                if (size >= 4) {
                    byte[] a = buf.toByteArray();
                    if (a[size - 4] == '\r' && a[size - 3] == '\n'
                            && a[size - 2] == '\r' && a[size - 1] == '\n') {
                        break;
                    }
                }
            }
            if (buf.size() == 0) return null;
            return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        @Override
        public void close() {
            running = false;
            try { serverSocket.close(); } catch (IOException ignored) {}
            for (Socket s : clientSockets) {
                try { s.close(); } catch (IOException ignored) {}
            }
            clientSockets.clear();
            acceptThread.interrupt();
            try { acceptThread.join(1000); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
