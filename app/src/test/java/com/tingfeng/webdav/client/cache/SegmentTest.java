package com.tingfeng.webdav.client.cache;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Segment 段模型单元测试：字段/长度/类型/toString/常量/块边界计算。
 */
public class SegmentTest {

    @Test
    public void testCachedSegmentBasic() {
        Segment seg = new Segment(Segment.Type.CACHED, 0, 1048576, 0);
        assertEquals(Segment.Type.CACHED, seg.getType());
        assertEquals(0, seg.getStart());
        assertEquals(1048576, seg.getEnd());
        assertEquals(1048576, seg.getLength());
        assertEquals(0, seg.getBlockIndex());
        assertTrue(seg.isCached());
    }

    @Test
    public void testNetworkSegment() {
        Segment seg = new Segment(Segment.Type.NETWORK, 2097152, 4194304, 2);
        assertEquals(Segment.Type.NETWORK, seg.getType());
        assertEquals(4194304 - 2097152, seg.getLength());
        assertEquals(2, seg.getBlockIndex());
        assertFalse(seg.isCached());
    }

    @Test
    public void testPartialBlockSegment() {
        // 块内部分区间：段起点/终点不落块边界（块内偏移 > 0）
        Segment seg = new Segment(Segment.Type.CACHED, 1572864, 2097152, 1);
        assertEquals(524288, seg.getLength());
        assertEquals(1, seg.getBlockIndex());
    }

    @Test
    public void testToString() {
        Segment seg = new Segment(Segment.Type.CACHED, 0, 1024, 0);
        String str = seg.toString();
        assertTrue(str.contains("CACHED"));
        assertTrue(str.contains("[0, 1024)"));
    }

    @Test
    public void testConstants() {
        // 1MB 块（用户确认保留）+ 32MB 网络段上限（单一常量，段构建/合并降级共用）
        assertEquals(1024 * 1024L, Segment.BLOCK_SIZE);
        assertEquals(32L * 1024 * 1024, Segment.MAX_NETWORK_SEGMENT_BYTES);
    }

    @Test
    public void testBlockBoundaryCalculation() {
        long blockSize = Segment.BLOCK_SIZE;

        assertEquals(0, 0 / blockSize);
        assertEquals(4, (5 * 1024 * 1024L - 1) / blockSize);

        long start = 1_572_864L;
        long end = 8_912_896L;
        assertEquals(1, start / blockSize);
        assertEquals(8, end / blockSize);
        // 双向闭环：块起点 = blockIndex * BLOCK_SIZE；块内偏移 = start - blockIndex * BLOCK_SIZE
        assertEquals(1_572_864L - 1L * blockSize, 524_288L);
        assertEquals(8L * blockSize, 8_388_608L);
    }
}
