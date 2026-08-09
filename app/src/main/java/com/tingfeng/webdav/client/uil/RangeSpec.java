package com.tingfeng.webdav.client.uil;

/**
 * HTTP Range 头解析结果（RFC 7233 §3.1）。
 * <p>
 * 仅支持单范围（bytes 单位），多范围（逗号分隔）取首个解析（不支持 multipart/byteranges）。
 * 解析失败（格式非法）返回 null，调用方（StreamingProxy）按 416 处理。
 */
public class RangeSpec {

    /** 区间类型 */
    public enum Type {
        /** 无 Range 头 → 200 全量流 */
        NONE,
        /** bytes=a- → 开放区间 [a, 文件末尾) */
        OPEN,
        /** bytes=a-b → 闭区间 [a, b]（含端点） */
        CLOSED,
        /** bytes=-n → 后缀区间，尾部 n 字节 */
        SUFFIX
    }

    /** 无 Range 头时的空规格 */
    public static final RangeSpec NONE = new RangeSpec(Type.NONE, 0, -1);

    /** 区间类型 */
    public final Type type;
    /** OPEN/CLOSED 的起始偏移；SUFFIX 不适用（-1） */
    public final long start;
    /** CLOSED 的结束偏移（含端点）；SUFFIX 的尾部字节数 n；OPEN 不适用（-1） */
    public final long end;

    private RangeSpec(Type type, long start, long end) {
        this.type = type;
        this.start = start;
        this.end = end;
    }

    /**
     * 解析 Range 头。
     *
     * @param header Range 头原始值
     * @return 解析结果；null/空 → {@link #NONE}；格式非法 → null（调用方按 416 处理）；
     *         多 Range（逗号分隔）→ 取首个解析
     */
    public static RangeSpec parse(String header) {
        if (header == null || header.isEmpty()) {
            return NONE;
        }
        // 多 Range 取首个（不支持 multipart/byteranges）；大小写不敏感；去空白（兼容旧实现宽松解析）
        String r = header.split(",", 2)[0].trim().replaceAll("\\s", "").toLowerCase();
        if (!r.startsWith("bytes=") || r.length() == 6) {
            return null;   // 非 bytes 单位或空值 → 非法
        }
        if (r.charAt(6) == '-') {
            // bytes=-n 后缀区间
            long n = parseLongSafe(r.substring(7));
            if (n <= 0) {
                return null;   // 0 或负后缀 → 非法（416）
            }
            return new RangeSpec(Type.SUFFIX, -1, n);
        }
        int dash = r.indexOf('-', 6);
        if (dash < 0) {
            return null;   // 无 '-'（如 bytes=100）→ RFC 7233 不支持单值格式 → 非法
        }
        long a = parseLongSafe(r.substring(6, dash));
        if (a < 0) {
            return null;   // 起始为负或解析失败 → 非法
        }
        if (dash == r.length() - 1) {
            // bytes=a- 开放区间
            return new RangeSpec(Type.OPEN, a, -1);
        }
        long b = parseLongSafe(r.substring(dash + 1));
        if (b < a) {
            return null;   // end < start → 非法（416）
        }
        return new RangeSpec(Type.CLOSED, a, b);
    }

    private static long parseLongSafe(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public String toString() {
        return "RangeSpec{type=" + type + ", start=" + start + ", end=" + end + '}';
    }
}
