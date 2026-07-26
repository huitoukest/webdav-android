package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.StreamReadParam;
import com.tingfeng.webdav.client.cache.StreamCacheProxy;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.SocketException;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

    static final int BUFFER_SIZE = 10240;
    static final int CACHE_BLOCK_SIZE = 1024 * 1024;

    private static final AtomicInteger POOL_COUNTER = new AtomicInteger(1);
    static final ThreadPoolExecutor THREAD_POOL = new ThreadPoolExecutor(
            8, 16, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            r -> new Thread(r, "http-pool-" + POOL_COUNTER.getAndIncrement()),
            new ThreadPoolExecutor.CallerRunsPolicy());

    public static HttpServerInfo<SimpleServer> startCachedServer(String ip, String fileId,
            Function<StreamReadParam, StreamInfo> inputStreamCallback,
            StreamCacheProxy cacheProxy, String fileName) {
        int port = findAvailablePort(8888);
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        SimpleServer server = HttpUtil.createServer(port)
                .setExecutor(THREAD_POOL)
                .addAction(fileMapName, (req, response) -> {
                    try {
                        Log.i("HttpServer", "收到请求: " + response.getHttpExchange().getRequestURI()
                                + " Range: " + req.getHeaders().getFirst("Range"));
                        OutputStream outputStream = response.getHttpExchange().getResponseBody();
                        String range = req.getHeaders().getFirst("Range");
                        if (cacheProxy != null) {
                            partDownFileWithCache(response, range, cacheProxy, outputStream, fileName);
                        } else {
                            partDownFile(req, response, inputStreamCallback, outputStream);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                        response.close();
                    }
                });
        server.start();
        String url = String.format("http://%s:%d", ip, port) + fileMapName;
        HttpServerInfo<SimpleServer> httpServerInfo = new HttpServerInfo<>();
        httpServerInfo.setServer(server);
        httpServerInfo.setUrl(url);
        return httpServerInfo;
    }

    private static void partDownFileWithCache(HttpServerResponse response, String range,
            StreamCacheProxy cacheProxy, OutputStream outputStream, String fileName) {
        // 无 Range 头 → 使用 cacheProxy.read(0, null) 使数据经过缓存层写入本地缓存（HTTP 200）
        if (range == null || range.isEmpty()) {
            Log.i("HttpServer", "无 Range 请求，通过 cacheProxy.read() 获取并缓存内容");
            // 主动探测文件总大小，确保 SimpleCachingInputStream 使用正确的 totalLength
            if (cacheProxy.getTotalLength() <= 0) {
                cacheProxy.probeTotalLength();
            }
            try (InputStream fullStream = cacheProxy.read(0, null)) {
                response.setHeader("Accept-Ranges", "bytes");
                response.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
                // 先发响应头，使用 chunked encoding（200 而非 206，因为无 Range 头）
                response.getHttpExchange().sendResponseHeaders(200, -1);
                // ★★★ 关键修复：sendResponseHeaders 之后重新获取输出流 ★★★
                OutputStream chunkedOut = response.getHttpExchange().getResponseBody();
                IoUtil.copy(fullStream, chunkedOut, BUFFER_SIZE);
                chunkedOut.flush();
            } catch (Exception e) {
                if (e instanceof IOException || (e instanceof IORuntimeException && e.getCause() instanceof IOException)) {
                    if (isClientDisconnect(e)) {
                        Log.w("HttpServer", "客户端断开连接（正常播放行为）");
                    } else {
                        Log.e("HttpServer", "WebDAV 上游错误: " + e.getMessage());
                        safeCloseExchange(response, 500);
                    }
                } else {
                    Log.w("HttpServer", "获取完整内容失败", e);
                    try { response.send(500); } catch (Exception ignored) {}
                }
            }
            return;
        }

        Long reqStart = 0L;
        Long reqEnd = null;
        if (range != null && range.length() > 0) {
            String r = range.toLowerCase().replaceAll("\\s*", "");
            if (r.contains("bytes=") && r.contains("-")) {
                String a = r.substring(6, r.indexOf("-"));
                reqStart = Long.parseLong(a);
                if (r.charAt(r.length() - 1) != '-') {
                    long endValue = Long.parseLong(r.substring(r.indexOf("-") + 1));
                    if (endValue >= reqStart) reqEnd = endValue;
                }
            }
        }
        if (cacheProxy.isCacheDisabled()) {
            Log.w("HttpServer", "缓存已关闭，通过 readAll 获取完整内容");
            try (InputStream fullStream = cacheProxy.readAll()) {
                response.setHeader("Accept-Ranges", "bytes");
                response.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
                response.send(200, -1);
                IoUtil.copy(fullStream, outputStream, BUFFER_SIZE);
            } catch (Exception e) {
                Log.e("HttpServer", "直连获取内容失败", e);
                try { response.send(500, -1); } catch (Exception ignored) {}
            }
            return;
        }
        // ★ 主动探测文件总大小：确保 totalLength 已知，避免 206 降级为 200
        // 通过 HEAD 请求获取上游 WebDAV 的 Content-Length
        if (cacheProxy.getTotalLength() <= 0) {
            cacheProxy.probeTotalLength();
        }
        // ★ 二次探测：HEAD 失败时尝试 Range: bytes=0-0 获取 Content-Range 头中的总大小
        //   某些 WebDAV 服务器不支持 HEAD 但支持 Range 请求
        if (cacheProxy.getTotalLength() <= 0) {
            cacheProxy.probeTotalLengthWithRange();
        }

        // ★ 开放区间 Range（如 bytes=0-），使用 cacheProxy.read(start, null) 流式读取
        if (reqEnd == null) {
            try (InputStream rangeStream = cacheProxy.read(reqStart, null)) {
                Log.i("HttpServer", "开放区间 Range 请求，通过 cacheProxy.read() 流式输出从 " + reqStart + " 开始");
                response.setHeader("Accept-Ranges", "bytes");
                response.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
                long totalLength = cacheProxy.getTotalLength();
                if (totalLength > 0) {
                    // 416 守卫：请求起始位置超出文件总长度（RFC 7233 §4.4）
                    if (reqStart >= totalLength) {
                        response.setHeader("Content-Range", "bytes */" + totalLength);
                        response.getHttpExchange().sendResponseHeaders(416, -1);
                        return;
                    }
                    // 总大小已知，设置 Content-Range 头后返回 206 Partial Content（RFC 7233 §4.2）
                    // read(reqStart, null) 已从正确偏移开始，无需手动 skip
                    response.setHeader("Content-Range", "bytes " + reqStart + "-" + (totalLength - 1) + "/" + totalLength);
                    long contentLength = totalLength - reqStart;
                    response.getHttpExchange().sendResponseHeaders(206, contentLength);
                    OutputStream bodyOut = response.getHttpExchange().getResponseBody();
                    IoUtil.copy(rangeStream, bodyOut, BUFFER_SIZE);
                    bodyOut.flush();
                } else {
                    // 总大小未知（双探失败），回退 readAll()：数据从 0 起始，HTTP 200，无缓存
                    // rangeStream 已从 reqStart 偏移，不适合 200 响应（播放器期待数据从 0 起始）
                    Log.w("HttpServer",
                            "开放区间 Range 请求但 totalLength 仍未知（双探失败），回退 readAll()");
                    try (InputStream fullStream = cacheProxy.readAll()) {
                        response.setHeader("Accept-Ranges", "bytes");
                        response.setContentType(
                                MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
                        response.getHttpExchange().sendResponseHeaders(200, -1);
                        OutputStream chunkedOut = response.getHttpExchange().getResponseBody();
                        IoUtil.copy(fullStream, chunkedOut, BUFFER_SIZE);
                        chunkedOut.flush();
                    } catch (Exception e2) {
                        if (e2 instanceof IOException
                                || (e2 instanceof IORuntimeException
                                        && e2.getCause() instanceof IOException)) {
                            if (isClientDisconnect(e2)) {
                                Log.w("HttpServer", "客户端断开连接（正常播放行为）");
                            } else {
                                Log.e("HttpServer", "WebDAV 上游错误: " + e2.getMessage());
                                safeCloseExchange(response, 500);
                            }
                        } else {
                            Log.w("HttpServer", "回退 readAll() 失败", e2);
                            try {
                                response.send(500);
                            } catch (Exception ignored) {}
                        }
                    }
                }
                return;
            } catch (Exception e) {
                if (e instanceof IOException || (e instanceof IORuntimeException && e.getCause() instanceof IOException)) {
                    if (isClientDisconnect(e)) {
                        Log.w("HttpServer", "客户端断开连接（正常播放行为）");
                    } else {
                        Log.e("HttpServer", "WebDAV 上游错误: " + e.getMessage());
                        safeCloseExchange(response, 500);
                    }
                } else {
                    Log.w("HttpServer", "开放区间 Range 读取失败", e);
                    try { response.send(500); } catch (Exception ignored) {}
                }
                return;
            }
        }
        long total = cacheProxy.getTotalLength();

        // 416 守卫：请求起始位置超出文件总长度（RFC 7233 §4.4）
        if (total > 0 && reqStart >= total) {
            response.setHeader("Content-Range", "bytes */" + total);
            try {
                response.getHttpExchange().sendResponseHeaders(416, -1);
            } catch (IOException e) {
                Log.w("HttpServer", "发送 416 响应头失败", e);
            }
            return;
        }

        try (InputStream cacheStream = cacheProxy.read(reqStart, reqEnd)) {
            // 已知 reqEnd != null，可直接计算 Content-Length，避免全量读入内存
            long contentLength = reqEnd - reqStart + 1;
            response.setHeader("Accept-Ranges", "bytes");
            // RFC 7233 §4.2: Content-Range 格式 "bytes start-end/total"，total <= 0 时使用 "*" 占位符
            if (total > 0) {
                response.setHeader("Content-Range", String.format("bytes %s-%s/%s", reqStart, reqEnd, total));
            } else {
                response.setHeader("Content-Range", String.format("bytes %s-%s/*", reqStart, reqEnd));
            }
            response.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
            // 先发响应头，再获取输出流进行流式拷贝，避免全量缓冲到内存
            response.getHttpExchange().sendResponseHeaders(206, contentLength);
            OutputStream bodyOut = response.getHttpExchange().getResponseBody();
            IoUtil.copy(cacheStream, bodyOut, BUFFER_SIZE);
        } catch (RangeNotSatisfiableException e) {
            Log.w("HttpServer", "Range 不满足: " + e.getMessage());
            long contentTotal = cacheProxy.getTotalLength();
            response.setHeader("Content-Range", "bytes */" + (contentTotal > 0 ? contentTotal : "*"));
            try {
                response.getHttpExchange().sendResponseHeaders(416, -1);
            } catch (IOException ex) {
                Log.w("HttpServer", "发送 416 响应头失败", ex);
            }
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("cache disabled")) {
                Log.w("HttpServer", "缓存降级，通过 readAll 直连", e);
                try (InputStream fullStream = cacheProxy.readAll()) {
                    response.setHeader("Accept-Ranges", "bytes");
                    response.setContentType(MimeType.getTypeByPath(fileName, ContentType.OCTET_STREAM.toString()));
                    response.send(200, -1);
                    IoUtil.copy(fullStream, outputStream, BUFFER_SIZE);
                } catch (Exception e2) {
                    Log.e("HttpServer", "直连获取内容失败", e2);
                    try { response.send(500, -1); } catch (Exception ignored) {}
                }
            } else if (isClientDisconnect(e)) {
                Log.w("HttpServer", "客户端断开连接（正常播放行为）");
            } else if (e instanceof IOException || (e instanceof IORuntimeException && e.getCause() instanceof IOException)) {
                Log.e("HttpServer", "WebDAV 上游错误: " + e.getMessage());
                safeCloseExchange(response, 500);
            } else {
                Log.w("HttpServer", "缓存读取失败", e);
                safeCloseExchange(response, 500);
            }
        }
    }

    public static HttpServerInfo<SimpleServer> startServer(String ip, Function<StreamReadParam, StreamInfo> inputStreamCallback, String fileName){
        int port = findAvailablePort(8888);
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        SimpleServer server = HttpUtil.createServer(port)
                .setExecutor(THREAD_POOL)
                .addAction(fileMapName, (req, response) -> {
                    try {
                        OutputStream outputStream = response.getHttpExchange().getResponseBody();
                        partDownFile(req, response, inputStreamCallback, outputStream);
                    } catch (Exception e) {
                        e.printStackTrace();
                        response.close();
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
     * 判断异常是否为客户端主动断开连接
     */
    private static boolean isClientDisconnect(Throwable e) {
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
        partDownFile(response, inputStreamCallback, range, outputStream);
    }

    /**
     * 分片断点续传下载
     * 请求转发到一个指定的文件，就像浏览器直接访问这个文件一样，如果遇到浏览器不认识的文件类型，则会下载它，支持断点续传。
     * 当isAttachment为true时会有下载提示框
     * 参见HTTP 协议 https://blog.csdn.net/hj520wj/article/details/46473921
     * @param response     (响应)
     * @throws Exception (异常)
     */
    public static void partDownFile(HttpServerResponse response, Function<StreamReadParam, StreamInfo> inputStreamCallback, String range, OutputStream outputStream){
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
