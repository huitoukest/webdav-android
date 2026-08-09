package com.tingfeng.webdav.client.uil;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * RangeSpec.parse 全分支单元测试：NONE/OPEN/CLOSED/SUFFIX/非法/多 Range/大小写/空白。
 */
public class RangeSpecTest {

    @Test
    public void testNullReturnsNone() {
        assertEquals(RangeSpec.Type.NONE, RangeSpec.parse(null).type);
    }

    @Test
    public void testEmptyReturnsNone() {
        assertEquals(RangeSpec.Type.NONE, RangeSpec.parse("").type);
    }

    @Test
    public void testOpenRange() {
        RangeSpec spec = RangeSpec.parse("bytes=100-");
        assertEquals(RangeSpec.Type.OPEN, spec.type);
        assertEquals(100, spec.start);
        assertEquals(-1, spec.end);
    }

    @Test
    public void testOpenRangeFromZero() {
        RangeSpec spec = RangeSpec.parse("bytes=0-");
        assertEquals(RangeSpec.Type.OPEN, spec.type);
        assertEquals(0, spec.start);
    }

    @Test
    public void testClosedRange() {
        RangeSpec spec = RangeSpec.parse("bytes=100-199");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(100, spec.start);
        assertEquals(199, spec.end);
    }

    @Test
    public void testClosedRangeSingleByte() {
        RangeSpec spec = RangeSpec.parse("bytes=0-0");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(0, spec.start);
        assertEquals(0, spec.end);
    }

    @Test
    public void testClosedRangeWholeFile() {
        RangeSpec spec = RangeSpec.parse("bytes=0-999");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(0, spec.start);
        assertEquals(999, spec.end);
    }

    @Test
    public void testSuffixRange() {
        RangeSpec spec = RangeSpec.parse("bytes=-1024");
        assertEquals(RangeSpec.Type.SUFFIX, spec.type);
        assertEquals(1024, spec.end);
        assertEquals(-1, spec.start);
    }

    @Test
    public void testSuffixOneByte() {
        RangeSpec spec = RangeSpec.parse("bytes=-1");
        assertEquals(RangeSpec.Type.SUFFIX, spec.type);
        assertEquals(1, spec.end);
    }

    @Test
    public void testInvalidNoDash() {
        assertNull(RangeSpec.parse("bytes=100"));
    }

    @Test
    public void testInvalidEndBeforeStart() {
        assertNull(RangeSpec.parse("bytes=100-99"));
    }

    @Test
    public void testInvalidZeroSuffix() {
        assertNull(RangeSpec.parse("bytes=-0"));
    }

    @Test
    public void testInvalidEmptySuffix() {
        assertNull(RangeSpec.parse("bytes=-"));
    }

    @Test
    public void testInvalidNonNumeric() {
        assertNull(RangeSpec.parse("bytes=abc-"));
        assertNull(RangeSpec.parse("bytes=0-xyz"));
        assertNull(RangeSpec.parse("bytes=0--5"));
    }

    @Test
    public void testInvalidNonBytesUnit() {
        assertNull(RangeSpec.parse("items=0-5"));
    }

    @Test
    public void testInvalidEmptyValue() {
        assertNull(RangeSpec.parse("bytes="));
    }

    @Test
    public void testMultiRangeTakesFirst() {
        RangeSpec spec = RangeSpec.parse("bytes=0-10, bytes=20-30");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(0, spec.start);
        assertEquals(10, spec.end);
    }

    @Test
    public void testCaseInsensitive() {
        RangeSpec spec = RangeSpec.parse("Bytes=0-5");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(0, spec.start);
        assertEquals(5, spec.end);
    }

    @Test
    public void testWhitespaceTolerant() {
        RangeSpec spec = RangeSpec.parse(" bytes= 0 - 10 ");
        assertEquals(RangeSpec.Type.CLOSED, spec.type);
        assertEquals(0, spec.start);
        assertEquals(10, spec.end);
    }
}
