package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.StreamReadParam;
import com.tingfeng.webdav.client.cache.StreamSource;
import com.tingfeng.webdav.client.cache.UpstreamStreamException;
import com.sun.net.httpserver.HttpExchange;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.io.IoUtil;
import cn.hutool.core.io.StreamProgress;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.http.ContentType;
import cn.hutool.http.HttpStatus;
import cn.hutool.http.HttpUtil;
import cn.hutool.http.server.HttpServerRequest;
import cn.hutool.http.server.HttpServerResponse;
import cn.hutool.http.server.SimpleServer;

public class HttpServer {

    static final int BUFFER_SIZE = 65536;
    static final int CACHE_BLOCK_SIZE = 1024 * 1024;

    /**
     * HTTP 内部只使用 1 个流工作线程：同一视频同时只处理一个 Range 流；
     * 客户端 seek 发起新请求时，新请求到达即抢占取消旧请求并关闭旧客户端连接
     * （真机 VLC 会保留旧连接不读，Android 阻塞 SocketChannel.write 不响应 interrupt，
     * 必须关闭底层 SocketChannel 才能唤醒旧处理器线程，随后单线程立即处理新请求）。
     * 多线程仅用于同时服务多个不同视频的场景，且禁止超过 4 个（当前一个播放会话仅 1 个）。
     */
    private static final int MAX_STREAM_WORKER_THREADS = 4;

    /** 当前正在流处理线程上执行的请求（单流线程模型下唯一一个；新请求到达时抢占） */
    private static final AtomicReference<ActiveRequest> ACTIVE_REQUEST = new AtomicReference<>();
    /** 请求提交序号：排队旧请求真正执行前发现已过期则直接丢弃（最新请求获胜） */
    private static final AtomicLong TASK_SEQ = new AtomicLong();
    private static final AtomicLong LATEST_SEQ = new AtomicLong();
    private static final ThreadLocal<Long> CURRENT_SEQ = new ThreadLocal<>();
    private static final AtomicReference<Thread> STREAM_THREAD = new AtomicReference<>();

    private static final ExecutorService STREAM_WORKER =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "stream-worker");
                t.setDaemon(true);
                STREAM_THREAD.set(t);
                return t;
            });

    /**
     * 单流线程调度（最新请求获胜）：
     * <ol>
     *   <li>新请求到达：记录最新序号，中止当前在途请求（取消数据源在途流/OkHttp Call，
     *       并关闭旧 exchange 的底层 SocketChannel 以解除 Android 不可中断的阻塞写，
     *       同时 interrupt 线程作为 JVM 环境兜底）；</li>
     *   <li>排队执行的旧请求在处理器入口比对序号，过期则直接关闭陈旧响应，不占用流线程。</li>
     * </ol>
     */
    private static final Executor STREAM_EXECUTOR = command -> {
        long seq = TASK_SEQ.incrementAndGet();
        LATEST_SEQ.set(seq);
        ActiveRequest active = ACTIVE_REQUEST.get();
        if (active != null) {
            active.abort();
        }
        STREAM_WORKER.execute(() -> {
            CURRENT_SEQ.set(seq);
            Thread.interrupted();               // 清除上一次抢占遗留的中断标记，避免影响本次写
            try {
                command.run();
            } finally {
                CURRENT_SEQ.remove();
            }
        });
    };

    /** 单请求抢占句柄：取消数据源当前在途流 + 关闭旧客户端 SocketChannel 解除写阻塞（幂等） */
    private static final class ActiveRequest {
        private final HttpExchange exchange;
        private final StreamSource source;
        private final AtomicBoolean aborted = new AtomicBoolean(false);

        ActiveRequest(HttpExchange exchange, StreamSource source) {
            this.exchange = exchange;
            this.source = source;
        }

        void abort() {
            if (!aborted.compareAndSet(false, true)) {
                return;
            }
            if (source != null) {
                try {
                    source.abortCurrentRequest();
                } catch (Exception ignored) {
                    // 抢占取消失败不阻塞新请求
                }
            }
            ClientChannelCloser.close(exchange);
            Thread worker = STREAM_THREAD.get();
            if (worker != null && worker != Thread.currentThread()) {
                // JVM 环境阻塞 SocketChannel.write 可被 interrupt 唤醒；Android 主要依赖上面 close(channel)
                worker.interrupt();
            }
        }
    }

    /**
     * 关闭旧客户端底层 SocketChannel（解除阻塞写）：
     * 反射访问随 APK 打入的 sun.net.httpserver 内部类
     * （HttpExchangeImpl.impl -> ExchangeImpl.getConnection() -> HttpConnection.chan）。
     * 仅关闭 channel，不调用 exchange.close()，避免 chunked 响应 close 争用 WriteStream 监视器死锁。
     */
    private static final class ClientChannelCloser {
        private static volatile boolean resolved;
        private static volatile boolean available;
        private static volatile Field implField;
        private static volatile Method getConnectionMethod;
        private static volatile Field chanField;

        static void close(HttpExchange exchange) {
            if (exchange == null) return;
            try {
                if (!resolved) {
                    resolve(exchange);
                }
                if (!available) return;
                Object impl = implField.get(exchange);
                if (impl == null) return;
                Object conn = getConnectionMethod.invoke(impl);
                if (conn == null) return;
                SocketChannel channel = (SocketChannel) chanField.get(conn);
                if (channel != null && channel.isOpen()) {
                    channel.close();
                    Log.d("HttpServer", "抢占: 已关闭旧客户端 SocketChannel");
                }
            } catch (Throwable t) {
                Log.w("HttpServer", "抢占: 关闭旧客户端连接异常: " + t);
            }
        }

        private static synchronized void resolve(HttpExchange exchange) {
            if (resolved) return;
            try {
                Field fImpl = exchange.getClass().getDeclaredField("impl");
                fImpl.setAccessible(true);
                Object impl = fImpl.get(exchange);
                if (impl == null) {
                    resolved = true;
                    available = false;
                    return;
                }
                Method m = impl.getClass().getDeclaredMethod("getConnection");
                m.setAccessible(true);
                Object conn = m.invoke(impl);
                if (conn == null) {
                    resolved = true;
                    available = false;
                    return;
                }
                Field fChan = conn.getClass().getDeclaredField("chan");
                fChan.setAccessible(true);
                implField = fImpl;
                getConnectionMethod = m;
                chanField = fChan;
                available = true;
                resolved = true;
            } catch (Throwable t) {
                resolved = true;
                available = false;
                Log.w("HttpServer", "解析旧客户端 SocketChannel 反射失败: " + t);
            }
        }
    }

    public static HttpServerInfo<SimpleServer> startCachedServer(String ip, String fileId,
            Function<StreamReadParam, StreamInfo> inputStreamCallback,
            StreamSource source, String fileName) {
        int port = findAvailablePort(8888);
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        SimpleServer server = HttpUtil.createServer(port)
                .setExecutor(STREAM_EXECUTOR)
                .addAction(fileMapName, (req, response) -> {
                    Long seqObj = CURRENT_SEQ.get();
                    long mySeq = seqObj != null ? seqObj : -1L;
                    HttpExchange exchange = response.getHttpExchange();
                    if (mySeq != LATEST_SEQ.get()) {
                        // 已有更新请求排队（快速连续 seek）：陈旧请求直接丢弃，不占用流线程
                        try { response.close(); } catch (Exception ignored) {}
                        return;
                    }
                    ActiveRequest active = new ActiveRequest(exchange, source);
                    if (source != null) {
                        source.beginRequest();      // 清除上一请求抢占状态（本请求重新开始）
                    }
                    ACTIVE_REQUEST.set(active);
                    if (mySeq != LATEST_SEQ.get()) {
                        // 发布前又来了更新请求：立即放弃，避免旧请求开始下载/写响应
                        ACTIVE_REQUEST.compareAndSet(active, null);
                        try { response.close(); } catch (Exception ignored) {}
                        return;
                    }
                    try {
                        Log.i("HttpServer", "收到请求: " + exchange.getRequestURI()
                                + " Range: " + req.getHeaders().getFirst("Range"));
                        if (source != null) {
                            // ★ 纯路由（SS-4）：协议语义全部收敛至 StreamingProxy
                            //   （206/200/416/Content-Range/Content-Length 守恒/断开检测/缓存/续传）
                            new StreamingProxy().handle(source, null, fileName, req, response);
                        } else {
                            OutputStream outputStream = exchange.getResponseBody();
                            partDownFile(req, response, inputStreamCallback, outputStream);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                        response.close();
                    } finally {
                        ACTIVE_REQUEST.compareAndSet(active, null);
                    }
                });
        server.start();
        String url = String.format("http://%s:%d", ip, port) + fileMapName;
        HttpServerInfo<SimpleServer> httpServerInfo = new HttpServerInfo<>();
        httpServerInfo.setServer(server);
        httpServerInfo.setUrl(url);
        return httpServerInfo;
    }

    public static HttpServerInfo<SimpleServer> startServer(String ip, Function<StreamReadParam, StreamInfo> inputStreamCallback, String fileName){
        int port = findAvailablePort(8888);
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        SimpleServer server = HttpUtil.createServer(port)
                .setExecutor(STREAM_EXECUTOR)
                .addAction(fileMapName, (req, response) -> {
                    Long seqObj = CURRENT_SEQ.get();
                    long mySeq = seqObj != null ? seqObj : -1L;
                    HttpExchange exchange = response.getHttpExchange();
                    if (mySeq != LATEST_SEQ.get()) {
                        try { response.close(); } catch (Exception ignored) {}
                        return;
                    }
                    ActiveRequest active = new ActiveRequest(exchange, null);
                    ACTIVE_REQUEST.set(active);
                    if (mySeq != LATEST_SEQ.get()) {
                        ACTIVE_REQUEST.compareAndSet(active, null);
                        try { response.close(); } catch (Exception ignored) {}
                        return;
                    }
                    try {
                        OutputStream outputStream = exchange.getResponseBody();
                        partDownFile(req, response, inputStreamCallback, outputStream);
                    } catch (Exception e) {
                        e.printStackTrace();
                        response.close();
                    } finally {
                        ACTIVE_REQUEST.compareAndSet(active, null);
                    }
                });
        server.start();
        String url = String.format("http://%s:%d", ip, port) + fileMapName;
        HttpServerInfo<SimpleServer> httpServerInfo = new HttpServerInfo();
        httpServerInfo.setServer(server);
        httpServerInfo.setUrl(url);
        return httpServerInfo;
    }

    /**
     * 检测指定端口是否可用，从 preferredPort 开始递增扫描。
     * 使用 ServerSocket 探测端口占用情况，返回第一个可用端口。
     * @param preferredPort 起始端口
     * @return 可用端口号
     * @throws RuntimeException 如果 100 个端口范围内均不可用
     */
    private static int findAvailablePort(int preferredPort) {
        for (int port = preferredPort; port < preferredPort + 100; port++) {
            try (ServerSocket ss = new ServerSocket(port)) {
                return ss.getLocalPort();
            } catch (IOException ignored) {
                // 端口被占用，尝试下一个
            }
        }
        throw new RuntimeException("No available port in range " + preferredPort + "-" + (preferredPort + 99));
    }

    /**
     * 判断异常是否为客户端主动断开连接。
     * <p>
     * 前置排除 {@link UpstreamStreamException}：上游 WebDAV 读失败属上游错误而非客户端断开，
     * 必须返回 false 使调用方走 500 快速失败（原逻辑对 SocketException 直接判定导致
     * 上游失败被误判为「客户端断开（正常播放行为）」，播放器等待约 39s 才感知失败）。
     */
    private static boolean isClientDisconnect(Throwable e) {
        if (e instanceof UpstreamStreamException) {
            return false;   // 上游 WebDAV 错误，非客户端断开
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
                        || lowerMsg.contains("stream closed");
            }
        }
        if (e instanceof IORuntimeException && e.getCause() != null) {
            return isClientDisconnect(e.getCause());
        }
        return false;
    }

    /**
     * 安全关闭 exchange，尝试发送错误响应，失败则直接关闭
     */
    private static void safeCloseExchange(HttpServerResponse response, int statusCode) {
        try {
            response.send(statusCode);
        } catch (Exception ignored) {
            try {
                response.close();
            } catch (Exception ignored2) {
                // 关闭失败也无需处理
            }
        }
    }

    public static void partDownFile(HttpServerRequest request,HttpServerResponse response,Function<StreamReadParam, StreamInfo> inputStreamCallback, OutputStream outputStream){
        String range = request.getHeaders().getFirst("Range");
        HttpartDownFile(response, inputStreamCallback, range, outputStream);
    }

    /**
     * 分片断点续传下载
     * 请求转发到一个指定的文件，就像浏览器直接访问这个文件一样，如果遇到浏览器不认识的文件类型，则会下载它，支持断点续传。
     * 当isAttachment为true时会有下载提示框
     * 参见HTTP 协议 https://blog.csdn.net/hj520wj/article/details/46473921
     * @param response     (响应)
     * @throws Exception (异常)
     */
    public static void HttpartDownFile(HttpServerResponse response, Function<StreamReadParam, StreamInfo> inputStreamCallback, String range, OutputStream outputStream){
        Log.i("原始请求header:",Optional.ofNullable(range).orElse(""));
        Long reqStart = null;
        Long reqEnd = null;
        //获取开始和结束大小
        if (range != null && range.length() > 0) {
            range = range.toLowerCase();
            //去除字符串中所有的不可见字符
            range = range.replaceAll("\\s*", "");
            //bytes=100
            if (range.contains("bytes=")) {
                if (range.contains("-")) {
                    String a = range.substring(6, range.indexOf("-"));
                    reqStart = Long.parseLong(a);
                    if (range.charAt(range.length() - 1) != '-') {
                        String b = range.substring(range.indexOf("-") + 1);
                        long endValue = Long.parseLong(b);
                        if(endValue >= reqStart) {
                            reqEnd = endValue;
                        }
                    }
                } else {
                    String a = range.substring(6);
                    reqStart = Long.parseLong(a);
                }
            }
        }
        if(reqStart != null && reqStart < 0){
            reqStart = 0L;
        }
        StreamReadParam streamReadParam = new StreamReadParam();
        streamReadParam.setStart(reqStart);
        streamReadParam.setEnd(reqEnd);
        StreamInfo streamInfo = inputStreamCallback.apply(streamReadParam);
        Long start = Optional.ofNullable(reqStart).orElse(0L);
        Long end = reqEnd;
        long length = streamInfo.getTotalLength();
        //end = Math.min(end, start + length - 1);
        boolean isCommonDownload = range == null || range.isEmpty() ||  !range.contains("bytes=") || !range.contains("-");
        long contentLength = streamInfo.getContentLength();
        response.setHeader("Accept-Ranges", "bytes");
        String respRange = "";
        respRange = String.format("bytes %s-%s/%s", start, end, length);
        if(end == null){
            respRange = String.format("bytes %s-%s/%s", start,length - 1, length);
        }
        Log.i("响应header:", String.format("length:%s,range:%s", contentLength, respRange));
        response.setHeader("Content-Range", respRange);
        response.setContentLength(contentLength);
        //response.setHeader("status", HttpStatus.HTTP_PARTIAL + "");
        response.setContentType(MimeType.getTypeByPath(streamInfo.getFilePathOrName(),ContentType.OCTET_STREAM.toString()));
        try {
            if(isCommonDownload || contentLength <= 0){
                response.send(streamInfo.getStatusCode(), length);
                //response.setHeader("Status Code", HttpStatus.HTTP_OK + "");
            }else {
                response.send(streamInfo.getStatusCode(), contentLength);
                //response.setHeader("Status Code", HttpStatus.HTTP_PARTIAL + "");
                //writeFileToOutStream(file,outputStream,start,end);
            }
            try(InputStream inputStream = streamInfo.getInputStream()){
                IoUtil.copy(inputStream, outputStream, BUFFER_SIZE, new StreamProgress() {
                    @Override
                    public void start() {

                    }

                    @Override
                    public void progress(long total, long progressSize) {
                        //限速
                        if(total % 20480 == 0){
                            ThreadUtil.sleep(1);
                        }
                    }

                    @Override
                    public void finish() {

                    }
                });
            }
        } catch (Exception e) {
            e.printStackTrace();
            //如果不是客户端终止的连接
            if(!(e instanceof IOException)){
                response.setHeader("status", HttpStatus.HTTP_NOT_FOUND + "");
            }
        }finally {
            if (streamInfo.getResponse() != null) {
                streamInfo.getResponse().close();
            }
        }
    }

    public static void writeFileToOutStream(File file, OutputStream outputStream, long rangeStartIndex, long rangeEndIndex) throws IOException {
        //数据传输
        InputStream in = null;
        OutputStream out = outputStream;
        long contentLength = rangeEndIndex - rangeStartIndex + 1;
        try {
            in = new FileInputStream(file);
            long len, remain = contentLength;
            byte[] buffer = new byte[contentLength > BUFFER_SIZE ? BUFFER_SIZE: (int) (contentLength + 1)];
            long plan = rangeStartIndex;
            while (plan > 0) {
                plan -= in.skip(plan);
            }
            while ((len = in.read(buffer)) != -1 && remain > 0) {
                int writeLen = (int) (remain < len ? remain : len);
                out.write(buffer, 0, writeLen);
                remain -= len;
            }
        } finally {
            try {
                if(in != null) {
                    in.close();
                }
                if(out != null){
                    out.close();
                }
            } catch (Exception e) {
                if(e.getMessage() != null && e.getMessage().contains("insufficient bytes written to stream")){
                    Log.i("HttpServer", "客户端关闭流");
                }
                e.printStackTrace();
            }
        }
    }
}
