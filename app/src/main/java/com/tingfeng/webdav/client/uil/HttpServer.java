package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.StreamReadParam;
import com.tingfeng.webdav.client.cache.StreamSource;
import com.tingfeng.webdav.client.cache.UpstreamStreamException;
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

    static final int BUFFER_SIZE = 65536;
    static final int CACHE_BLOCK_SIZE = 1024 * 1024;

    private static final AtomicInteger POOL_COUNTER = new AtomicInteger(1);
    static final ThreadPoolExecutor THREAD_POOL = new ThreadPoolExecutor(
            8, 16, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            r -> new Thread(r, "http-pool-" + POOL_COUNTER.getAndIncrement()),
            new ThreadPoolExecutor.CallerRunsPolicy());

    public static HttpServerInfo<SimpleServer> startCachedServer(String ip, String fileId,
            Function<StreamReadParam, StreamInfo> inputStreamCallback,
            StreamSource source, String fileName) {
        int port = findAvailablePort(8888);
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        SimpleServer server = HttpUtil.createServer(port)
                .setExecutor(THREAD_POOL)
                .addAction(fileMapName, (req, response) -> {
                    try {
                        Log.i("HttpServer", "收到请求: " + response.getHttpExchange().getRequestURI()
                                + " Range: " + req.getHeaders().getFirst("Range"));
                        if (source != null) {
                            // ★ 纯路由（SS-4）：协议语义全部收敛至 StreamingProxy
                            //   （206/200/416/Content-Range/Content-Length 守恒/断开检测/缓存/续传/限流）
                            new StreamingProxy().handle(source, null, fileName, req, response);
                        } else {
                            OutputStream outputStream = response.getHttpExchange().getResponseBody();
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
