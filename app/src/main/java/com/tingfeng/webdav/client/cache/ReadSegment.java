package com.tingfeng.webdav.client.cache;

/**
 * 读取段 — 表示单个连续的读取区域。
 * 每个段要么是本地缓存命中（CACHED），要么是需要网络请求（NETWORK）。
 * <p>
 * 所有文件偏移使用：start（包含），end（不包含）。
 */
public class ReadSegment {

    public enum Type {
        /** 本地缓存命中，从 {cacheDir}/{blockIndex}.cache 直接读取 */
        CACHED,
        /** 未命中缓存，需从 WebDAV 通过 HTTP Range 请求获取 */
        NETWORK
    }

    private final Type type;
    private final long start;       // 文件绝对偏移起始（包含）
    private final long end;         // 文件绝对偏移结束（不包含）
    private final int blockIndex;   // 所属块索引（CACHED 时表示块号，NETWORK 时表示起始块号）

    public ReadSegment(Type type, long start, long end, int blockIndex) {
        this.type = type;
        this.start = start;
        this.end = end;
        this.blockIndex = blockIndex;
    }

    public Type getType() { return type; }

    /** 段在文件中的起始偏移（包含） */
    public long getStart() { return start; }

    /** 段在文件中的结束偏移（不包含） */
    public long getEnd() { return end; }

    /** 段长度（字节） */
    public long getLength() { return end - start; }

    /** 段对应的块索引 */
    public int getBlockIndex() { return blockIndex; }

    /** 当前段是否已被缓存（仅 CACHED 类型有缓存文件） */
    public boolean isCached() { return type == Type.CACHED; }

    @Override
    public String toString() {
        return String.format("ReadSegment{%s [%d, %d) len=%d block=%d}",
                type, start, end, getLength(), blockIndex);
    }
}
