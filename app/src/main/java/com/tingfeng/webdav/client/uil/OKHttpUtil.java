package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.thegrizzlylabs.sardineandroid.impl.SardineException;
import com.thegrizzlylabs.sardineandroid.impl.handler.InputStreamResponseHandler;
import com.thegrizzlylabs.sardineandroid.util.SardineUtil;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.Credentials;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class OKHttpUtil {
    /** 不可变客户端持有者：client/key 成对发布，避免无锁快路径读到错配的凭证/客户端 */
    private static final class ClientHolder {
        final OkHttpClient client;
        final String key;

        ClientHolder(OkHttpClient client, String key) {
            this.client = client;
            this.key = key;
        }
    }

    private static volatile ClientHolder clientHolder;
    private static ConnectionPool HTTP_POOL = new ConnectionPool(8, 60, TimeUnit.SECONDS);

    public static OkHttpClient getClient(String username,String password){
        String key = username + "\u0000" + password;
        ClientHolder holder = clientHolder;
        if (holder != null && key.equals(holder.key)) {
            return holder.client;
        }
        synchronized (OKHttpUtil.class) {
            holder = clientHolder;
            if (holder == null || !key.equals(holder.key)) {
                OkHttpClient.Builder builder = new OkHttpClient.Builder()
                        .connectionPool(HTTP_POOL)
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(30, TimeUnit.SECONDS)
                        .retryOnConnectionFailure(true)
                        ;
                builder.addInterceptor(new AuthenticationInterceptor(username, password));
                holder = new ClientHolder(builder.build(), key);
                clientHolder = holder;
            }
            return holder.client;
        }
    }

    public static Response getResponse(String url, String username, String password, Map<String,String> headers) throws IOException {
        OkHttpClient client = getClient(username, password);
        Request.Builder builder = new Request.Builder()
                .url(url);
        builder.headers(Headers.of(headers));
        Request request = builder.build();

        Response response = client.newCall(request).execute();
        if (!response.isSuccessful()) {
            String message = "Error contacting " + response.request().url();
            // 失败响应必须关闭，避免响应体/连接泄漏（连接归还共享 HTTP_POOL 复用）
            response.close();
            throw new SardineException(message, response.code(), response.message());
        }
        /*ResponseBody responseBody = response.body();
        try (Reader responseReader = responseBody.charStream()) {
        }
        finally {
            responseBody.close();
        }*/
        return response;
    }


    public static class RangeResponse {
        private final int code;
        private final InputStream body;
        private final long totalLength;

        public RangeResponse(int code, InputStream body, long totalLength) {
            this.code = code;
            this.body = body;
            this.totalLength = totalLength;
        }

        public int getCode() {
            return code;
        }

        public InputStream getBody() {
            return body;
        }

        public long getTotalLength() {
            return totalLength;
        }
    }

    /**
     * 手动发送带 Range 头的 HTTP 请求并自行判断响应状态码
     * 绕过 getResponse() 中 isSuccessful() 检查（416 会直接抛异常）
     *
     * @param url      请求地址
     * @param username 用户名
     * @param password 密码
     * @param start    起始字节
     * @param end      结束字节（可为 null 表示到文件末尾）
     * @return RangeResponse 包含状态码、输入流和总长度
     * @throws IOException                   请求失败或非预期状态码
     * @throws RangeNotSatisfiableException  服务器返回 416
     */
    public static RangeResponse executeRangeRequest(String url, String username, String password, long start, Long end) throws IOException, RangeNotSatisfiableException {
        OkHttpClient client = getClient(username, password);

        String rangeValue = end != null ? "bytes=" + start + "-" + end : "bytes=" + start + "-";
        Request request = new Request.Builder()
                .url(url)
                .header("Range", rangeValue)
                .build();

        long requestStart = System.currentTimeMillis();
        Response response = client.newCall(request).execute();
        long costMills = System.currentTimeMillis() - requestStart;

        int code = response.code();
        Log.d("OKHttpUtil", "Range 请求 url=" + url + " range=" + rangeValue
                + " code=" + code + " 耗时=" + costMills + "ms");

        if (code == 416) {
            response.close();
            throw new RangeNotSatisfiableException();
        }

        if (code == 200) {
            // 200 响应表示服务器不支持 Range 请求（或请求不含 Range 头），返回的是完整文件内容
            // 此时 contentLength 即为文件总大小（totalLength），作为 RangeResponse.totalLength 返回
            long contentLength = response.body().contentLength();
            return new RangeResponse(200, response.body().byteStream(), contentLength);
        }

        if (code == 206) {
            String contentRange = response.header("Content-Range");
            long totalLength = parseTotalLength(contentRange, start);
            return new RangeResponse(206, response.body().byteStream(), totalLength);
        }

        response.close();
        throw new IOException("Unexpected response code: " + code);
    }

    /**
     * 从 Content-Range 头解析文件总大小
     * 格式: "bytes start-end/total"
     *
     * @param contentRange Content-Range 头值
     * @param start        起始字节（用于兜底）
     * @return 文件总大小，解析失败返回 0
     */
    public static long parseTotalLength(String contentRange, long start) {
        if (contentRange == null) {
            return 0;
        }
        int slashIndex = contentRange.lastIndexOf('/');
        if (slashIndex < 0) {
            return 0;
        }
        String totalStr = contentRange.substring(slashIndex + 1);
        if ("*".equals(totalStr)) {
            return 0;
        }
        try {
            return Long.parseLong(totalStr);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 发送 HEAD 请求获取文件总大小（Content-Length）
     * 用于在发送 Range 请求前探测文件总大小，避免 StreamCacheProxy 因 totalLength 未知
     * 而降级为 200 响应而非 206 Partial Content。
     *
     * @param url      请求地址
     * @param username WebDAV 用户名
     * @param password WebDAV 密码
     * @return Content-Length 值，HEAD 请求失败或服务器未返回 Content-Length 时返回 -1
     */
    public static long headContentLength(String url, String username, String password) {
        try {
            OkHttpClient client = getClient(username, password);
            Request request = new Request.Builder()
                    .url(url)
                    .head()
                    .build();
            long requestStart = System.currentTimeMillis();
            Response response = client.newCall(request).execute();
            long costMills = System.currentTimeMillis() - requestStart;
            if (!response.isSuccessful()) {
                Log.d("OKHttpUtil", "HEAD 请求失败 url=" + url + " code=" + response.code()
                        + " 耗时=" + costMills + "ms");
                response.close();
                return -1;
            }
            // 注意：OkHttp 对 HEAD 响应不承诺 body，body().contentLength() 恒无效，
            // 必须直接读取响应头 Content-Length。
            String contentLength = response.header("Content-Length");
            long length = -1;
            if (contentLength != null) {
                try {
                    length = Long.parseLong(contentLength.trim());
                } catch (NumberFormatException ignored) {
                    length = -1;
                }
            }
            Log.d("OKHttpUtil", "HEAD 请求 url=" + url + " contentLength=" + length
                    + " 耗时=" + costMills + "ms");
            response.close();
            return length > 0 ? length : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static class AuthenticationInterceptor implements Interceptor {

        private String userName;
        private String password;

        public AuthenticationInterceptor(String userName, String password) {
            this.userName = userName;
            this.password = password;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request().newBuilder().addHeader("Authorization", Credentials.basic(userName, password, SardineUtil.standardUTF8())).build();
            return chain.proceed(request);
        }
    }
}
