package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.tingfeng.webdav.client.cache.StreamSource;
import com.tingfeng.webdav.client.cache.UpstreamStreamException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketException;

import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.io.IoUtil;
import cn.hutool.http.ContentType;
import cn.hutool.http.server.HttpServerRequest;
import cn.hutool.http.server.HttpServerResponse;

/**
 * 流媒体代理——HTTP 206 Partial Content 语义完整实现（RFC 7233）。
 * <p>
 * 协议语义（206/200/416/Content-Range/Content-Length 守恒/客户端断开检测）全部收敛于此，
 * 不感知缓存/网络细节；数据经 {@link StreamSource} 契约获取。
 *
 * <pre>
 * 分支语义:
 *   NONE   → 200 全量流（total 已知 → 固定 Content-Length；未知 → chunked）
 *   OPEN   → 206 + Content-Range: bytes a-(total-1)/total + Content-Length: total-a
 *   CLOSED → 206 + Content-Range: bytes a-b/total + Content-Length: b-a+1（end 超界截断至 total-1）
 *   SUFFIX → 206 + Content-Range: bytes (total-n)-(total-1)/total + Content-Length: min(n, total)
 *   非法/越界 → 416 + Content-Range: bytes * /total（total 未知 → bytes * / *）
 * </pre>
 *
 * 客户端断开（写 body 抛 IOException）→ 静默关闭本次请求流（close 链取消上游，不调会话级
 * {@link StreamSource#cancel()}——会话级取消会误杀同会话并发 seek 请求，SS-5 卡死根因）；
 * Content-Length 守恒：固定长度响应实际写出字节计数，不足/超出 → Log.e（协议违约即缺陷）。
 */
public class StreamingProxy {

    private static final String TAG = "StreamingProxy";
    private static final int BUFFER_SIZE = 65536;

    /**
     * 处理一次流媒体请求。协议语义（206/200/416/Content-Range/Content-Length 守恒/断开检测）
     * 全部收敛于此，不感知缓存/网络细节。
     *
     * @param source      数据源（StreamSource 契约）
     * @param rangeHeader Range 头原始值（null 则回退从 req 头读取）
     * @param fileName    文件名（用于 Content-Type 推断）
     * @param req         请求（rangeHeader 为空时的兜底来源）
     * @param resp        响应（hutool SimpleServer）
     * @throws IOException 协议层无法处理的 IO 异常（正常路径内部已处理）
     */
    public void handle(StreamSource source, String rangeHeader, String fileName,
                       HttpServerRequest req, HttpServerResponse resp) throws IOException {
        String range = (rangeHeader == null || rangeHeader.isEmpty())
                ? req.getHeaders().getFirst("Range") : rangeHeader;
        // HEAD 探测：仅回响应头，绝不打开/写出 body（总长交数据源内部探测）
        if (req != null && "HEAD".equalsIgnoreCase(req.getMethod())) {
            handleHead(source, fileName, resp);
            return;
        }
        RangeSpec spec = RangeSpec.parse(range);
        Log.i(TAG, "handle: range='" + range + "' → " + spec);
        if (spec == null) {
            // 非法 Range → 416（total 未知时 Content-Range: bytes */*）
            send416(resp, source.getTotalLength());
            return;
        }
        switch (spec.type) {
            case NONE:
                handleNone(source, fileName, resp);
                break;
            case OPEN:
                handleOpen(source, spec.start, fileName, resp);
                break;
            case CLOSED:
                handleClosed(source, spec.start, spec.end, fileName, resp);
                break;
            case SUFFIX:
                handleSuffix(source, spec.end, fileName, resp);
                break;
            default:
                send416(resp, source.getTotalLength());
        }
    }

    /**
     * HEAD 探测：仅回响应头，不打开/写出 body（JDK HttpServer 对 HEAD 强制无 body）。
     * 最佳努力触发总长探测，成功时带上 Content-Length；失败也不抛异常。
     */
    private void handleHead(StreamSource source, String fileName, HttpServerResponse resp) {
        try {
            long total = ensureTotal(source);
            resp.setHeader("Accept-Ranges", "bytes");
            resp.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
            if (total > 0) {
                resp.setHeader("Content-Length", String.valueOf(total));
            }
            // JDK HttpServer：HEAD 请求传 -1 表示无 body，不写任何响应体
            resp.getHttpExchange().sendResponseHeaders(200, -1);
        } catch (IOException e) {
            Log.w(TAG, "HEAD 响应头发送失败: " + e.getMessage());
        }
    }

    /**
     * NONE 分支：200 全量流。total 已知 → 固定 Content-Length；未知 → chunked（-1）。
     */
    private void handleNone(StreamSource source, String fileName, HttpServerResponse resp) {
        long total = source.getTotalLength();
        Log.i(TAG, "分支=NONE(200全量), total=" + total);
        writeBody(source, 0, null, fileName, resp, 200, total > 0 ? total : -1, null);
    }

    /**
     * OPEN 分支：206 + Content-Range: bytes a-(total-1)/total + Content-Length: total-a。
     * total 未知 → 探测；探测失败降级 200 chunked 全量流（数据从 0 起始，播放器可播但无法拖动）。
     */
    private void handleOpen(StreamSource source, long start, String fileName,
                            HttpServerResponse resp) {
        long total = ensureTotal(source);
        if (total <= 0) {
            Log.w(TAG, "OPEN 分支 total 未知（探测失败），降级 200 chunked 全量流");
            handleNone(source, fileName, resp);
            return;
        }
        if (start >= total) {
            Log.i(TAG, "416 守卫: start=" + start + " >= total=" + total);
            send416(resp, total);
            return;
        }
        long contentLength = total - start;
        writeBody(source, start, null, fileName, resp, 206, contentLength,
                "bytes " + start + "-" + (total - 1) + "/" + total);
    }

    /**
     * CLOSED 分支：206 + Content-Range: bytes a-b/total + Content-Length: b-a+1。
     * total > 0 时 end 超界截断至 total-1（RFC 7233 §5.4）；total 未知（探测失败）→ total 位用 * 占位。
     */
    private void handleClosed(StreamSource source, long start, long end, String fileName,
                              HttpServerResponse resp) {
        long total = ensureTotal(source);
        if (total <= 0 && end == Long.MAX_VALUE) {
            // 总长未知且 end 取 long 上限：无法计算 Content-Length（end+1 溢出），
            // 与 OPEN 分支一致降级 200 chunked 全量流（避免发送巨大/负长度头）
            Log.w(TAG, "CLOSED end=Long.MAX_VALUE 且 total 未知，降级 200 chunked 全量流");
            handleNone(source, fileName, resp);
            return;
        }
        if (total > 0) {
            if (start >= total) {
                Log.i(TAG, "416 守卫: start=" + start + " >= total=" + total);
                send416(resp, total);
                return;
            }
            end = Math.min(end, total - 1);
        }
        long contentLength = end - start + 1;
        if (contentLength <= 0) {
            // long 溢出（total 未知且 end=Long.MAX_VALUE 等）：不可表示的长度非法 → 416
            send416(resp, total);
            return;
        }
        String contentRange = total > 0
                ? "bytes " + start + "-" + end + "/" + total
                : "bytes " + start + "-" + end + "/*";
        writeBody(source, start, end, fileName, resp, 206, contentLength, contentRange);
    }

    /**
     * SUFFIX 分支：206 + Content-Range: bytes (total-n)-(total-1)/total + Content-Length: min(n, total)。
     * total 未知（探测失败）→ 无法计算起点 → 416（bytes * / *）；
     * n > total → 返回整个文件（RFC 7233 §5.3.4）。
     */
    private void handleSuffix(StreamSource source, long n, String fileName,
                              HttpServerResponse resp) {
        long total = ensureTotal(source);
        if (total <= 0) {
            Log.w(TAG, "SUFFIX 分支 total 未知（探测失败），无法满足 → 416");
            send416(resp, -1);
            return;
        }
        long start = Math.max(total - n, 0);
        handleClosed(source, start, total - 1, fileName, resp);
    }

    /**
     * 确保 total 已知：未知时直接触发实现方内部探测（HEAD → Range: bytes=0-0）。
     * 不再通过 open(0, 0) 假打开触发——探测是数据源内部职责，幂等且失败不抛异常。
     */
    private long ensureTotal(StreamSource source) {
        long total = source.getTotalLength();
        if (total > 0) {
            return total;
        }
        try {
            if (source.ensureTotalLength()) {
                return source.getTotalLength();
            }
        } catch (Exception e) {
            Log.w(TAG, "触发总长探测异常: " + e.getMessage());
        }
        return source.getTotalLength();
    }

    /**
     * 统一流式输出：发响应头 → 拷贝 body → 客户端断开检测/Content-Length 守恒监测。
     *
     * @param status          HTTP 状态码
     * @param declaredLength  声明 Content-Length（&gt;0 时计数守恒监测；-1 表示 chunked）
     * @param contentRange    Content-Range 头值（null 不发送，如 200 全量）
     * <p>
     * 注意：JDK com.sun.net.httpserver 的 sendResponseHeaders 语义为
     * {@code 0 = chunked}、{@code -1 = 无 body（Content-Length: 0）}——内部约定
     * {@code -1 = chunked} 必须转换为 JDK 的 {@code 0}（旧实现传 -1 导致 200 chunked
     * 分支实际输出空 body，是"彻底无法播放"的可疑根因之一）。
     */
    private void writeBody(StreamSource source, long start, Long end, String fileName,
                           HttpServerResponse resp, int status, long declaredLength,
                           String contentRange) {
        boolean headersSent = false;
        try (InputStream in = source.open(start, end)) {
            resp.setHeader("Accept-Ranges", "bytes");
            resp.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
            if (contentRange != null) {
                resp.setHeader("Content-Range", contentRange);
            }
            resp.getHttpExchange().sendResponseHeaders(status, declaredLength == -1 ? 0 : declaredLength);
            headersSent = true;
            OutputStream bodyOut = resp.getHttpExchange().getResponseBody();
            if (declaredLength > 0) {
                CountingOutputStream counted = new CountingOutputStream(bodyOut);
                IoUtil.copy(in, counted, BUFFER_SIZE);
                checkContentLength(counted, declaredLength);
            } else {
                IoUtil.copy(in, bodyOut, BUFFER_SIZE);
            }
            bodyOut.flush();
        } catch (Exception e) {
            if (!headersSent) {
                // 响应头未发：416 优先返回 Range Not Satisfiable；被新请求抢占/客户端断开静默收尾；其余 500
                // 注意：不得调用 source.cancel()——会话级取消会误杀同会话并发 seek 请求
                // （SS-5 根因修复）；本次请求的上游流由 try-with-resources close 链关闭
                if (e instanceof RangeNotSatisfiableException) {
                    send416(resp, source.getTotalLength());
                } else if (isClientDisconnect(e)) {
                    Log.w(TAG, "请求在响应头发送前被取消/客户端断开: " + e.getMessage());
                } else {
                    Log.e(TAG, "数据源打开失败(500): " + e.getMessage(), e);
                    safeSendError(resp, 500);
                }
            } else if (isClientDisconnect(e)) {
                // 客户端断开（seek/退出正常播放行为）：仅记录日志，本次请求流由
                // try-with-resources close 链关闭（取消本次请求在途 OkHttp Call）
                // 不得调用 source.cancel()（会话级取消误杀并发请求是第三次快进卡死根因，SS-5）
                Log.w(TAG, "客户端断开连接（正常播放行为），请求流由 close 链关闭");
            } else {
                Log.e(TAG, "响应体输出失败: " + e.getMessage(), e);
                // 响应头已发出但数据不足：主动 abort exchange，让客户端立即感知截断，
                // 而不是等待永远补齐不了的 Content-Length 字节（一直挂起）
                try {
                    resp.getHttpExchange().close();
                } catch (Exception ignored) {
                    // 关闭失败无需处理
                }
            }
        }
    }

    /**
     * 416 Range Not Satisfiable：total 已知 → Content-Range: bytes * /total；
     * total 未知 → bytes * / *（继承旧实现 HttpServer.java:271 语义）。
     */
    private void send416(HttpServerResponse resp, long total) {
        Log.i(TAG, "416 Range Not Satisfiable, total=" + total);
        resp.setHeader("Content-Range", "bytes */" + (total > 0 ? total : "*"));
        try {
            resp.getHttpExchange().sendResponseHeaders(416, -1);
        } catch (IOException e) {
            Log.w(TAG, "发送 416 响应头失败", e);
        }
    }

    /**
     * 判断异常是否为客户端主动断开连接。
     * <p>
     * 前置排除 {@link UpstreamStreamException}：上游 WebDAV 读失败属上游错误而非客户端断开，
     * 必须返回 false 使调用方按上游错误处理（原逻辑对 SocketException 直接判定导致
     * 上游失败被误判为「客户端断开」，播放器等待约 39s 才感知失败）。
     */
    private static boolean isClientDisconnect(Throwable e) {
        if (e instanceof UpstreamStreamException) {
            return false;
        }
        if (e instanceof java.nio.channels.ClosedChannelException) {
            // 抢占关闭旧 SocketChannel 或客户端断开：正常取消，不当上游错误刷栈
            return true;
        }
        if (e instanceof java.nio.channels.AsynchronousCloseException) {
            // 抢占时 interrupt 流线程关闭 SocketChannel 写（ClosedByInterruptException 等）属正常取消
            return true;
        }
        if (e instanceof SocketException) {
            return true;
        }
        if (e instanceof IOException) {
            String msg = e.getMessage();
            if (msg != null) {
                String lowerMsg = msg.toLowerCase();
                return lowerMsg.contains("broken pipe")
                        || lowerMsg.contains("reset")
                        || lowerMsg.contains("socket closed")
                        || lowerMsg.contains("connection reset")
                        || lowerMsg.contains("stream closed")
                        || lowerMsg.contains("取消")
                        || lowerMsg.contains("cancel");
            }
        }
        if (e instanceof IORuntimeException && e.getCause() != null) {
            return isClientDisconnect(e.getCause());
        }
        return false;
    }

    /**
     * 安全发送错误响应，失败则直接关闭。
     */
    private static void safeSendError(HttpServerResponse resp, int statusCode) {
        try {
            resp.send(statusCode);
        } catch (Exception ignored) {
            try {
                resp.close();
            } catch (Exception ignored2) {
                // 关闭失败也无需处理
            }
        }
    }

    /**
     * Content-Length 守恒监测：实际写出字节数与声明长度不一致 → Log.e（协议违约即缺陷）。
     */
    private static void checkContentLength(CountingOutputStream counted, long expected) {
        long actual = counted.getCount();
        if (actual != expected) {
            Log.e(TAG, "Content-Length 不守恒: 期望=" + expected + ", 实际=" + actual
                    + "（数据源缺陷，防回归监测）");
        }
    }

    /**
     * 输出字节计数包装流：统计实际写出字节数，用于 Content-Length 守恒校验。
     */
    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream out;
        private long count;

        CountingOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }

        long getCount() {
            return count;
        }
    }
}
