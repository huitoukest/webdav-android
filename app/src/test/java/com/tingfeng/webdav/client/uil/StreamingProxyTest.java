package com.tingfeng.webdav.client.uil;

import com.tingfeng.webdav.client.cache.StreamSource;

import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.Arrays;
import java.util.Random;

import cn.hutool.http.server.SimpleServer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * StreamingProxy HTTP 206 语义集成测试：真实 hutool SimpleServer + HttpURLConnection。
 * <p>
 * 覆盖：200（全量/未知 chunked）、206（OPEN/CLOSED/SUFFIX/超界截断/超长后缀）、
 * 416（越界/非法格式/未知 total * / *）、OPEN 探测失败降级 200、Content-Range/Content-Length 头语义。
 */
public class StreamingProxyTest {

    private static final String PATH = "/test.mp4";

    private SimpleServer server;
    private int port;

    @After
    public void tearDown() {
        if (server != null) {
            server.getRawServer().stop(0);
            server = null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 200 分支
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testNoRangeReturns200WithFullBody() throws Exception {
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, 1000));
        HttpResult r = request(port, null);
        assertEquals(200, r.status);
        assertEquals(1000, r.contentLength);
        assertNull(r.contentRange);
        assertArrayEquals(data, r.body);
    }

    @Test
    public void testNoRangeUnknownTotalChunked() throws Exception {
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, -1));
        HttpResult r = request(port, null);
        assertEquals(200, r.status);
        assertEquals(-1, r.contentLength);   // chunked
        assertArrayEquals(data, r.body);
    }

    // ═══════════════════════════════════════════════════════════════
    // 206 分支
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testOpenRangeReturns206() throws Exception {
        byte[] data = randomData(1000);
        FakeSource source = new FakeSource(data, 1000);
        startServer(source);
        HttpResult r = request(port, "bytes=100-");
        assertEquals(206, r.status);
        assertEquals("bytes 100-999/1000", r.contentRange);
        assertEquals(900, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 100, 1000), r.body);
        // total 已知（>0）→ ensureTotal 不触发探测 open，仅正式 open 1 次
        assertEquals(1, source.openCount);
    }

    @Test
    public void testClosedRangeReturns206() throws Exception {
        byte[] data = randomData(1000);
        FakeSource source = new FakeSource(data, 1000);
        startServer(source);
        HttpResult r = request(port, "bytes=100-199");
        assertEquals(206, r.status);
        assertEquals("bytes 100-199/1000", r.contentRange);
        assertEquals(100, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 100, 200), r.body);
    }

    @Test
    public void testClosedRangeSingleByte() throws Exception {
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, 1000));
        HttpResult r = request(port, "bytes=0-0");
        assertEquals(206, r.status);
        assertEquals("bytes 0-0/1000", r.contentRange);
        assertEquals(1, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 0, 1), r.body);
    }

    @Test
    public void testClosedRangeEndBeyondTotalClipped() throws Exception {
        // RFC 7233 §5.4: end 超界时截断至 total-1，Content-Length 守恒
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, 1000));
        HttpResult r = request(port, "bytes=500-2000");
        assertEquals(206, r.status);
        assertEquals("bytes 500-999/1000", r.contentRange);
        assertEquals(500, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 500, 1000), r.body);
    }

    @Test
    public void testSuffixRangeReturns206() throws Exception {
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, 1000));
        HttpResult r = request(port, "bytes=-100");
        assertEquals(206, r.status);
        assertEquals("bytes 900-999/1000", r.contentRange);
        assertEquals(100, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 900, 1000), r.body);
    }

    @Test
    public void testSuffixExceedsTotalReturnsWholeFile() throws Exception {
        // RFC 7233 §5.3.4: suffix 超长 → 返回整个文件
        byte[] data = randomData(1000);
        startServer(new FakeSource(data, 1000));
        HttpResult r = request(port, "bytes=-2000");
        assertEquals(206, r.status);
        assertEquals("bytes 0-999/1000", r.contentRange);
        assertEquals(1000, r.contentLength);
        assertArrayEquals(data, r.body);
    }

    // ═══════════════════════════════════════════════════════════════
    // 416 分支
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testOpenRangeStartBeyondTotal416() throws Exception {
        startServer(new FakeSource(randomData(1000), 1000));
        HttpResult r = request(port, "bytes=1000-");
        assertEquals(416, r.status);
        assertEquals("bytes */1000", r.contentRange);
    }

    @Test
    public void testClosedRangeStartBeyondTotal416() throws Exception {
        startServer(new FakeSource(randomData(1000), 1000));
        HttpResult r = request(port, "bytes=2000-3000");
        assertEquals(416, r.status);
        assertEquals("bytes */1000", r.contentRange);
    }

    @Test
    public void testInvalidFormat416() throws Exception {
        startServer(new FakeSource(randomData(1000), 1000));
        HttpResult r = request(port, "bytes=abc");
        assertEquals(416, r.status);
        assertEquals("bytes */1000", r.contentRange);
    }

    @Test
    public void testInvalidFormatUnknownTotal416StarStar() throws Exception {
        // total 未知 → Content-Range: bytes * / *（继承 HttpServer.java:271 语义）
        startServer(new FakeSource(randomData(1000), -1));
        HttpResult r = request(port, "bytes=abc");
        assertEquals(416, r.status);
        assertEquals("bytes */*", r.contentRange);
    }

    @Test
    public void testSuffixUnknownTotal416() throws Exception {
        // SUFFIX 分支探测失败（total 未知）→ 无法计算起点 → 416 bytes * / *
        FakeSource source = new FakeSource(randomData(1000), -1);
        source.probeFails = true;
        startServer(source);
        HttpResult r = request(port, "bytes=-100");
        assertEquals(416, r.status);
        assertEquals("bytes */*", r.contentRange);
    }

    // ═══════════════════════════════════════════════════════════════
    // 探测失败降级
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testOpenProbeFailureFallsBackTo200Chunked() throws Exception {
        // OPEN 分支探测失败 → 降级 200 chunked 全量流（数据从 0 起始）
        byte[] data = randomData(1000);
        FakeSource source = new FakeSource(data, -1);
        source.probeFails = true;
        startServer(source);
        HttpResult r = request(port, "bytes=100-");
        assertEquals(200, r.status);
        assertEquals(-1, r.contentLength);
        assertArrayEquals(data, r.body);
    }

    @Test
    public void testClosedRangeUnknownTotal206Star() throws Exception {
        // CLOSED 分支探测失败（total 未知）→ 206 + Content-Range: bytes a-b/*
        byte[] data = randomData(1000);
        FakeSource source = new FakeSource(data, -1);
        source.probeFails = true;
        startServer(source);
        HttpResult r = request(port, "bytes=100-199");
        assertEquals(206, r.status);
        assertEquals("bytes 100-199/*", r.contentRange);
        assertEquals(100, r.contentLength);
        assertArrayEquals(Arrays.copyOfRange(data, 100, 200), r.body);
    }

    // ═══════════════════════════════════════════════════════════════
    // SS-5 断开路径回归（第三次快进卡死根因）
    // ═══════════════════════════════════════════════════════════════

    @Test
    public void testSourceOpen416MapsTo416Response() throws Exception {
        // 数据源 open 抛 RangeNotSatisfiableException（响应头未发）→ 代理映射 416 而非 500
        FakeSource source = new FakeSource(randomData(1000), 1000);
        source.throwRangeOnOpen = true;
        startServer(source);
        HttpResult r = request(port, "bytes=100-199");
        assertEquals(416, r.status);
        assertEquals("bytes */1000", r.contentRange);
    }

    @Test
    public void testHeadRequestDoesNotOpenBodyStream() throws Exception {
        byte[] data = randomData(1000);
        FakeSource source = new FakeSource(data, 1000);
        startServer(source);
        HttpURLConnection conn = (HttpURLConnection)
                new URL("http://127.0.0.1:" + port + PATH).openConnection();
        conn.setRequestMethod("HEAD");
        assertEquals(200, conn.getResponseCode());
        // HEAD 仅回响应头，不得打开/写出 body（否则会浪费上游 Range 请求并触发写错误）
        assertEquals(0, source.openCount);
        conn.disconnect();
    }

    @Test
    public void testClientDisconnectDoesNotCancelSource() throws Exception {
        // SS-5 根因回归：客户端断开（seek 正常行为）不得调用 source.cancel()——
        // cancel() 是会话级取消（BlockCacheStreamSource 关闭 activeStreams 全部流），
        // 会误杀同会话并发 seek 请求（第三次快进卡死根因，plan SS-5 E1-E7）。
        // 本次请求的上游流由 try-with-resources close 链关闭，断开路径仅记录日志。
        byte[] data = randomData(8 * 1024 * 1024);
        FakeSource source = new FakeSource(data, data.length);
        startServer(source);
        HttpURLConnection conn = (HttpURLConnection)
                new URL("http://127.0.0.1:" + port + PATH).openConnection();
        conn.setRequestProperty("Range", "bytes=0-");
        conn.connect();
        InputStream in = conn.getInputStream();
        // 仅读取少量数据后立即断开：服务器端仍在写 body → 触发 isClientDisconnect 分支
        assertTrue("应读到部分响应体", in.read(new byte[65536]) > 0);
        in.close();
        conn.disconnect();
        awaitServerHandled(source);
        assertFalse("断开路径不得调用 source.cancel()（会话级取消误杀并发 seek 请求）", source.cancelled);
    }

    /**
     * 等待服务器端完成请求收尾：数据流已被 try-with-resources 关闭（streamCloseCount >= 1）
     * 后再留余量让 catch 分支执行完（close 先于 catch 执行，Java try-with-resources 语义）。
     */
    private void awaitServerHandled(FakeSource source) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && source.streamCloseCount == 0) {
            Thread.sleep(20);
        }
        Thread.sleep(200);
    }

    // ═══════════════════════════════════════════════════════════════
    // 测试设施
    // ═══════════════════════════════════════════════════════════════

    private void startServer(FakeSource source) throws IOException {
        server = new SimpleServer(new InetSocketAddress(0));   // 随机端口
        port = server.getAddress().getPort();
        server.addAction(PATH, (req, resp) -> {
                    try {
                        new StreamingProxy().handle(source,
                                req.getHeaders().getFirst("Range"), "test.mp4", req, resp);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        server.start();
    }

    private static HttpResult request(int port, String range) throws IOException {
        HttpURLConnection conn = (HttpURLConnection)
                new URL("http://127.0.0.1:" + port + PATH).openConnection();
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
        byte[] buf = new byte[4096];
        int len;
        while ((len = in.read(buf)) != -1) {
            out.write(buf, 0, len);
        }
        return out.toByteArray();
    }

    private static byte[] randomData(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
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

    /**
     * 内存数据源：模拟 StreamSource 契约（[start, end] 含端点；end=null 到末尾）。
     * probeFails=true 时 open(0, 0) 探测流抛 IOException（模拟上游探测失败）。
     * streamCloseCount 记录服务器端 close 请求流的次数（try-with-resources 收尾信号）。
     */
    private static final class FakeSource implements StreamSource {
        final byte[] data;
        final long total;
        volatile boolean probeFails;
        volatile boolean throwRangeOnOpen;
        volatile int openCount;
        volatile int streamCloseCount;
        volatile boolean cancelled;

        FakeSource(byte[] data, long total) {
            this.data = data;
            this.total = total;
        }

        @Override
        public long getTotalLength() {
            return total;
        }

        @Override
        public InputStream open(long start, Long end) throws IOException {
            openCount++;
            if (throwRangeOnOpen) {
                throw new RangeNotSatisfiableException();
            }
            if (probeFails && end != null && end == 0L) {
                throw new IOException("simulated probe failure");
            }
            if (start < 0 || start >= data.length) {
                throw new IOException("invalid start: " + start);
            }
            int from = (int) start;
            int to = (end == null) ? data.length : (int) Math.min(end + 1, data.length);
            if (to <= from) {
                throw new IOException("invalid range: [" + start + "," + end + "]");
            }
            final InputStream raw = new ByteArrayInputStream(data, from, to - from);
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    return raw.read();
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return raw.read(b, off, len);
                }

                @Override
                public void close() throws IOException {
                    streamCloseCount++;
                    raw.close();
                }
            };
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public void close() {
        }
    }
}
