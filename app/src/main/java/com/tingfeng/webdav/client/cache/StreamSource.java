package com.tingfeng.webdav.client.cache;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/**
 * 流媒体数据源契约——代理层（StreamingProxy）与数据层（BlockCacheStreamSource）的边界。
 * <p>
 * 代理层只依赖本接口完成 HTTP 206/200/416 语义，不感知缓存/网络实现细节。
 * 实现方（BlockCacheStreamSource）内部处理：缓存查询/网络抓取/落盘/限流/重试/续传/总长度探测。
 */
public interface StreamSource extends Closeable {

    /**
     * 文件总长度（字节），未知返回 -1。
     * <p>
     * 实现方保证：首次 {@link #open(long, Long)} 前内部完成探测（HEAD → Range: bytes=0-0 二级），
     * 探测成功后本方法返回真实总长；探测失败保持 -1（代理层据此降级 200 chunked 或 416）。
     */
    long getTotalLength();

    /**
     * 触发总长度探测（实现方内部 HEAD → Range 0-0 两级探测，幂等、失败不抛异常）。
     * 默认实现仅查询 getTotalLength()（兼容测试假数据源）。
     *
     * @return true 表示总长度已知（getTotalLength() > 0）
     */
    default boolean ensureTotalLength() {
        return getTotalLength() > 0;
    }

    /**
     * 打开 {@code [start, end]}（含端点）范围的数据流；{@code end} 为 null 表示到文件末尾。
     *
     * @param start 起始偏移（包含，>= 0）
     * @param end   结束偏移（包含）；null 表示到文件末尾
     * @return 范围数据流（调用方负责关闭）
     * @throws IOException 上游失败（网络中断等），实现方应包装为 {@link UpstreamStreamException}
     */
    InputStream open(long start, Long end) throws IOException;

    /**
     * 取消所有进行中的网络请求（会话关闭时由实现方 close() 链调用），防止上游响应/连接滞留泄漏。
     * 幂等，可重复调用。
     * <p>
     * 请求级取消由各请求流的 close() 承担——代理层断开路径只需关闭本次请求流
     * （try-with-resources close 链：取消本次请求在途 OkHttp Call 并关闭响应），
     * 不得调用本方法：会话级取消会误杀同会话并发 seek 请求（SS-5 第三次快进卡死根因）。
     */
    void cancel();

    /**
     * 抢占当前在途数据请求（单流工作线程收到新请求时调用）：标记当前请求流取消并
     * 取消其在途网络 Call，但不关闭数据源本身（后续新请求仍复用同一缓存/数据源）。
     * 默认无操作（兼容测试假数据源）。
     */
    default void abortCurrentRequest() {
    }

    /**
     * 新请求开始处理（单流工作线程在响应新请求前调用），清除上一请求的抢占取消状态。
     * 默认无操作（兼容测试假数据源）。
     */
    default void beginRequest() {
    }
}
