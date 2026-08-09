package com.tingfeng.webdav.client.cache;

import com.tingfeng.webdav.client.uil.RangeNotSatisfiableException;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * SegmentReader 读取逻辑单元测试：顺序拼接 / 断点续传（≤3 次、段切换重置、合并段真实区间守卫）/
 * 打开重试（2 次、416 先行排除）/ 限长截断 / 合并降级（32MB 上限、真实块停止）。
 * <p>
 * 全部外部 IO 经 SegmentOpener 注入内存模拟流——逻辑路径确定性可测（纯编排逻辑）。
 */
public class SegmentReaderTest {

    private static final int MB = 1024 * 1024;

    // ═══════════════════════════════════════════════════════════════
    // 拼接与截断
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testEmptySegmentsReturnsEof() throws Exception {
        SegmentReader reader = new SegmentReader(new ArrayList<Segment>());
        assertEquals(-1, reader.read());
        assertEquals(-1, reader.read(new byte[16], 0, 16));
    }

    @Test
    public void testSingleCachedSegmentTruncatedToSegmentLength() throws Exception {
        // 缓存文件流比段长（块文件 1MB > 段区间 512KB）→ LimitInputStream 精确截断
        byte[] fileData = randomData(MB);                    // 底层"文件"1MB
        FakeOpener opener = new FakeOpener(fileData);
        opener.cachedBlocks.add(0);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB / 2, 0)));
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(Arrays.copyOfRange(fileData, 0, MB / 2), out);
        assertTrue(opener.networkRequests.isEmpty());
    }

    @Test
    public void testSequentialMixedSegments() throws Exception {
        // CACHED + NETWORK + CACHED 顺序拼接，输出与文件区间严格一致
        byte[] fileData = randomData(2 * MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.cachedBlocks.add(0);
        opener.cachedBlocks.add(1);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB, 0),
                new Segment(Segment.Type.NETWORK, MB, MB + MB / 2, 1),
                new Segment(Segment.Type.CACHED, MB + MB / 2, 2 * MB, 1)));
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        // 网络请求恰 1 次，区间 = NETWORK 段
        assertEquals(1, opener.networkRequests.size());
        assertEquals(MB, opener.networkRequests.get(0).getStart());
        assertEquals(MB + MB / 2, opener.networkRequests.get(0).getEnd());
    }

    @Test
    public void testSingleByteReads() throws Exception {
        byte[] fileData = randomData(5000);
        FakeOpener opener = new FakeOpener(fileData);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, 5000, 0)));
        reader.setSegmentOpener(opener);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = reader.read()) != -1) {
            out.write(b);
        }
        assertArrayEquals(fileData, out.toByteArray());
    }

    // ═══════════════════════════════════════════════════════════════
    // 断点续传
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testNetworkInterruptResumesOnce() throws Exception {
        // 读到 400KB 处上游 RST → 从真实 position 续传（≤3 次内重建）→ 数据完整
        byte[] fileData = randomData(MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.interruptStreamNos.add(1);
        opener.interruptAfter = 400 * 1024;
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, MB, 0)));
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(2, opener.networkRequests.size());
        // 续传区间基于真实 position/segmentEnd
        assertEquals(400 * 1024L, opener.networkRequests.get(1).getStart());
        assertEquals(MB, opener.networkRequests.get(1).getEnd());
    }

    @Test
    public void testNetworkInterruptExceedsLimitThrows() throws Exception {
        // 连续中断超 3 次上限 → 放弃并抛 UpstreamStreamException（500 快速失败）
        byte[] fileData = randomData(MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.interruptStreamNos.addAll(Arrays.asList(1, 2, 3, 4));   // 连续 4 个流中断
        opener.interruptAfter = 400 * 1024;
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, MB, 0)));
        reader.setSegmentOpener(opener);

        assertThrows(UpstreamStreamException.class, reader);
        // 首次中断 + 3 次续传重建 = 4 次请求（第 4 次流重建后检查超限放弃）
        assertEquals(4, opener.networkRequests.size());
    }

    @Test
    public void testResumeCountResetOnSegmentSwitch() throws Exception {
        // 每段内中断 2 次（< 上限 3）→ 段切换重置计数 → 两段均续传成功
        byte[] fileData = randomData(2 * MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.interruptStreamNos.addAll(Arrays.asList(1, 2, 4, 5));   // 每段前 2 个流中断
        opener.interruptAfter = 100 * 1024;
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, MB, 0),
                new Segment(Segment.Type.NETWORK, MB, 2 * MB, 1)));
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        // 段1: 初始+续传1+续传2（第3次检查超限前）；段2 同理 → 6 个请求
        assertEquals(6, opener.networkRequests.size());
    }

    @Test
    public void testMergedSegmentResumeBasedOnRealRange() throws Exception {
        // ★ 合并降级段守卫回归：segments[currentSegIdx] 类型为 CACHED（被合并的最后一个段），
        //   若续传守卫依赖 seg 类型会误拒绝——必须基于 currentStream 真实区间续传
        byte[] fileData = randomData(2 * MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.interruptStreamNos.add(1);
        opener.interruptAfter = MB + 12 * 8192;   // 中断点对齐读缓冲（8192 倍数）→ 精确位置
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB, 0),        // 丢失 → 合并
                new Segment(Segment.Type.CACHED, MB, 2 * MB, 1))); // 丢失 → 合并
        reader.setSegmentOpener(opener);
        List<Integer> cacheMissBlocks = new ArrayList<>();
        reader.setOnCacheMiss(cacheMissBlocks::add);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(2, opener.networkRequests.size());
        assertEquals(MB + 12 * 8192L, opener.networkRequests.get(1).getStart());  // 真实区间
        assertEquals(2 * MB, opener.networkRequests.get(1).getEnd());
        assertEquals(Arrays.asList(0, 1), cacheMissBlocks);
    }

    // ═══════════════════════════════════════════════════════════════
    // 打开重试
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testOpenNetworkRetriesAfterTransientFailure() throws Exception {
        byte[] fileData = randomData(100 * 1024);
        FakeOpener opener = new FakeOpener(fileData);
        opener.networkFailuresBeforeSuccess = 1;   // 第 1 次打开失败 → 500ms 后重试成功
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, 100 * 1024, 0)));
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(2, opener.networkRequests.size());
    }

    @Test
    public void testOpenNetworkRetryExhaustedThrows() throws Exception {
        byte[] fileData = randomData(1024);
        FakeOpener opener = new FakeOpener(fileData);
        opener.networkFailuresBeforeSuccess = 2;   // 2 次尝试全部失败
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, 1024, 0)));
        reader.setSegmentOpener(opener);

        assertThrows(UpstreamStreamException.class, reader);
        assertEquals(2, opener.networkRequests.size());   // 恰 2 次尝试，不无限重试
    }

    @Test
    public void testRangeNotSatisfiableNotRetried() throws Exception {
        // 416 先行排除：不重试、不包装，原样抛出（直达上层 416 分支）
        byte[] fileData = randomData(1024);
        FakeOpener opener = new FakeOpener(fileData);
        opener.throwRangeNotSatisfiable = true;
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, 1024, 0)));
        reader.setSegmentOpener(opener);

        assertThrows(RangeNotSatisfiableException.class, reader);
        assertEquals(1, opener.networkRequests.size());   // 无重试
    }

    // ═══════════════════════════════════════════════════════════════
    // 合并降级
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testCacheMissFallsBackToNetwork() throws Exception {
        // 单 CACHED 段丢失（幽灵索引）→ 降级网络请求，区间 = 段区间
        byte[] fileData = randomData(MB);
        FakeOpener opener = new FakeOpener(fileData);      // cachedBlocks 为空 → 打开返回 null
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB, 0)));
        reader.setSegmentOpener(opener);
        List<Integer> cacheMissBlocks = new ArrayList<>();
        reader.setOnCacheMiss(cacheMissBlocks::add);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(1, opener.networkRequests.size());
        assertEquals(Arrays.asList(0), cacheMissBlocks);
    }

    @Test
    public void testCacheMissMergesConsecutiveLostSegments() throws Exception {
        // 连续 3 个丢失 CACHED 段 → 合并为单个 NETWORK 请求（一次恢复 seek 目标区域）
        byte[] fileData = randomData(3 * MB);
        FakeOpener opener = new FakeOpener(fileData);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB, 0),
                new Segment(Segment.Type.CACHED, MB, 2 * MB, 1),
                new Segment(Segment.Type.CACHED, 2 * MB, 3 * MB, 2)));
        reader.setSegmentOpener(opener);
        List<Integer> cacheMissBlocks = new ArrayList<>();
        reader.setOnCacheMiss(cacheMissBlocks::add);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(1, opener.networkRequests.size());
        assertEquals(0, opener.networkRequests.get(0).getStart());
        assertEquals(3 * MB, opener.networkRequests.get(0).getEnd());
        assertEquals(Arrays.asList(0, 1, 2), cacheMissBlocks);
    }

    @Test
    public void testMergeStopsAtRealCachedBlock() throws Exception {
        // 丢失段后遇真实缓存块 → 停止合并；真实块后续按 CACHED 读取
        byte[] fileData = randomData(2 * MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.cachedBlocks.add(1);                    // block 1 真实存在
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, MB, 0),             // 丢失
                new Segment(Segment.Type.CACHED, MB, MB + MB / 2, 1),   // 真实
                new Segment(Segment.Type.CACHED, MB + MB / 2, 2 * MB, 1))); // 真实
        reader.setSegmentOpener(opener);

        byte[] out = readAll(reader);
        assertArrayEquals(fileData, out);
        assertEquals(1, opener.networkRequests.size());   // 仅丢失段 1 次网络请求
        assertEquals(0, opener.networkRequests.get(0).getStart());
        assertEquals(MB, opener.networkRequests.get(0).getEnd());
    }

    @Test
    public void testMergeRespectsMaxSegmentBytes() throws Exception {
        // 合并长度超 32MB 上限 → 停止合并，剩余丢失段下一轮降级（多段切分）
        byte[] fileData = randomData(1024);              // 数据短，流读至文件尾即 EOF
        FakeOpener opener = new FakeOpener(fileData);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.CACHED, 0, 20L * MB, 0),          // 丢失
                new Segment(Segment.Type.CACHED, 20L * MB, 40L * MB, 20),  // 丢失
                new Segment(Segment.Type.CACHED, 40L * MB, 60L * MB, 40))); // 丢失
        reader.setSegmentOpener(opener);

        readAll(reader);
        assertEquals(3, opener.networkRequests.size());   // 每段独立降级请求
        // 每段长度 ≤ 32MB 上限
        for (Segment req : opener.networkRequests) {
            assertTrue("段超 32MB 上限: " + req,
                    req.getLength() <= Segment.MAX_NETWORK_SEGMENT_BYTES);
        }
        assertEquals(20L * MB, opener.networkRequests.get(0).getEnd());
    }

    // ═══════════════════════════════════════════════════════════════
    // close 语义
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testCloseReturnsEofAndRunsOnCloseOnce() throws Exception {
        byte[] fileData = randomData(MB);
        FakeOpener opener = new FakeOpener(fileData);
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, MB, 0)));
        reader.setSegmentOpener(opener);
        final int[] onCloseCount = {0};
        reader.setOnClose(() -> onCloseCount[0]++);

        assertEquals(fileData[0] & 0xFF, reader.read());
        reader.close();
        reader.close();                                   // 幂等
        assertEquals(-1, reader.read());                  // close 后 EOF
        assertEquals(1, onCloseCount[0]);
    }

    @Test
    public void testCloseDuringInterruptSkipsResume() throws Exception {
        // 续传期间播放器断开 → closed 检查跳过重建，直接抛（不续传、不阻塞）
        byte[] fileData = randomData(MB);
        FakeOpener opener = new FakeOpener(fileData);
        opener.interruptStreamNos.add(1);
        opener.interruptAfter = 100 * 1024;
        SegmentReader reader = new SegmentReader(Arrays.asList(
                new Segment(Segment.Type.NETWORK, 0, MB, 0)));
        reader.setSegmentOpener(opener);
        opener.interruptHook = () -> {
            try {
                reader.close();          // 中断瞬间播放器断开
            } catch (IOException ignored) {
                // close 失败无影响（中断仍会抛出）
            }
        };

        assertThrows(UpstreamStreamException.class, reader);
        assertEquals(1, opener.networkRequests.size());   // 无续传重建请求
        // 断开后 read 幂等返回 EOF
        assertEquals(-1, reader.read());
    }

    // ═══════════════════════════════════════════════════════════════
    // 测试设施
    // ═══════════════════════════════════════════════════════════════

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }

    private static void assertThrows(Class<? extends IOException> expected, InputStream in) {
        try {
            readAll(in);
            fail("expected " + expected.getSimpleName() + " but read completed");
        } catch (IOException e) {
            assertTrue("expected " + expected.getSimpleName() + " but got " + e,
                    expected.isInstance(e));
        }
    }

    private static byte[] randomData(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    /**
     * 内存模拟 opener：缓存块集合 + 网络请求记录 + 瞬态失败/中断注入。
     */
    private static class FakeOpener implements SegmentReader.SegmentOpener {

        final byte[] fileData;                    // 全文件内容
        final Set<Integer> cachedBlocks = new HashSet<>();
        final List<Segment> networkRequests = new ArrayList<>();

        int networkFailuresBeforeSuccess;         // >0: 前 N 次 openNetwork 抛 IOException
        boolean throwRangeNotSatisfiable;         // true: openNetwork 抛 416
        final Set<Integer> interruptStreamNos = new HashSet<>();  // 带中断点的流序号（1-based）
        long interruptAfter = -1;                 // 中断绝对偏移（读到该位置抛 UpstreamStreamException）
        Runnable interruptHook;                   // 中断抛出前执行（模拟中断瞬间播放器断开）

        FakeOpener(byte[] fileData) {
            this.fileData = fileData;
        }

        @Override
        public boolean isCached(int blockIndex) {
            return cachedBlocks.contains(blockIndex);
        }

        @Override
        public InputStream openCached(Segment seg) {
            if (!cachedBlocks.contains(seg.getBlockIndex())) {
                return null;                       // 缓存文件不存在（幽灵索引/被清理）
            }
            // 模拟未截断的缓存文件流（文件比段长）——截断由 SegmentReader 的 LimitInputStream 完成
            return new ByteArrayInputStream(fileData, (int) seg.getStart(),
                    fileData.length - (int) seg.getStart());
        }

        @Override
        public InputStream openNetwork(Segment seg) throws IOException {
            networkRequests.add(seg);
            if (throwRangeNotSatisfiable) {
                throw new RangeNotSatisfiableException();
            }
            if (networkFailuresBeforeSuccess > 0) {
                networkFailuresBeforeSuccess--;
                throw new IOException("simulated transient open failure");
            }
            boolean interrupt = interruptStreamNos.contains(networkRequests.size());
            return new NetworkStream(fileData, seg.getStart(), seg.getEnd(),
                    interrupt ? interruptAfter : -1, interruptHook);
        }
    }

    /**
     * 内存模拟网络段流：实现 ResumableStream（position/segmentEnd 真实区间）；
     * 可选中断点——读到指定绝对偏移时抛 UpstreamStreamException（模拟 CDN RST）。
     */
    private static class NetworkStream extends InputStream implements SegmentReader.ResumableStream {

        private final byte[] data;
        private long pos;                          // 文件绝对偏移（当前读位置）
        private final long end;                    // 文件绝对终点（不包含）
        private final long interruptAt;            // >=0: 读到该绝对偏移抛中断
        private final Runnable interruptHook;      // 中断抛出前执行
        private volatile boolean closed;

        NetworkStream(byte[] data, long start, long end, long interruptAt,
                      Runnable interruptHook) {
            this.data = data;
            this.pos = start;
            this.end = end;
            this.interruptAt = interruptAt;
            this.interruptHook = interruptHook;
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n == -1 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("stream closed");
            }
            if (pos >= end) {
                return -1;
            }
            if (interruptAt >= 0 && pos >= interruptAt) {
                if (interruptHook != null) {
                    interruptHook.run();
                }
                throw new UpstreamStreamException("simulated upstream read interrupt (RST)", null);
            }
            int avail = (int) Math.min(len, Math.min(end - pos, data.length - pos));
            if (avail <= 0) {
                return -1;
            }
            System.arraycopy(data, (int) pos, b, off, avail);
            pos += avail;
            return avail;
        }

        @Override
        public long getPosition() { return pos; }

        @Override
        public long getSegmentEnd() { return end; }

        @Override
        public void close() { closed = true; }
    }
}
