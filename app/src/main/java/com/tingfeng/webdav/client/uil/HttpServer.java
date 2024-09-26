package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.StreamReadParam;
import com.tingfeng.webdav.client.support.AsyncTaskExecutor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.Function;

import cn.hutool.core.io.FileUtil;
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
    private static SimpleServer simpleServer;
    public static void main(String[] args) throws FileNotFoundException {
    }

    public static HttpServerInfo<SimpleServer> startServer(String ip,Function<StreamReadParam, StreamInfo> inputStreamCallback, String fileName){
        //URLEncoder.encode(file.getName(),"")
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        if(simpleServer != null){
            simpleServer.getRawServer().stop(3);
        }
        simpleServer = HttpUtil.createServer(8888)
                .setExecutor(new AsyncTaskExecutor(6))
                .addAction(fileMapName, (req, response) -> {
                    try {
                        OutputStream outputStream = response.getHttpExchange().getResponseBody();
                        partDownFile(req, response, inputStreamCallback, outputStream);
                    } catch (Exception e) {
                        e.printStackTrace();
                        response.close();
                    }
                });
        simpleServer.start();
        String url = String.format(String.format("http://%s:8888", ip) + fileMapName);
        /*showUrlDialog(url, e -> {
            simpleServer.getRawServer().stop(1);
            simpleServer = null;
        });*/
        HttpServerInfo<SimpleServer> httpServerInfo = new HttpServerInfo();
        httpServerInfo.setServer(simpleServer);
        httpServerInfo.setUrl(url);
        return httpServerInfo;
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
                if(e.getMessage().contains("insufficient bytes written to stream")){
                    System.out.println("客户端关闭流");
                }
                e.printStackTrace();
            }
        }
    }
}
