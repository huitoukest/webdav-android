package com.tingfeng.webdav.client.uil;

import com.thegrizzlylabs.sardineandroid.impl.SardineException;
import com.thegrizzlylabs.sardineandroid.impl.handler.InputStreamResponseHandler;
import com.thegrizzlylabs.sardineandroid.util.SardineUtil;

import java.io.IOException;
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
    private static OkHttpClient okHttpClient;
    private static ConnectionPool HTTP_POOL = new ConnectionPool(5, 5, TimeUnit.SECONDS);

    public static OkHttpClient getClient(String username,String password){
        if(okHttpClient == null){
            synchronized (OKHttpUtil.class) {
                if(okHttpClient == null){
                    OkHttpClient.Builder builder = new OkHttpClient.Builder()
                            .connectionPool(HTTP_POOL)
                            .connectTimeout(30,TimeUnit.SECONDS)
                            .readTimeout(1,TimeUnit.DAYS)
                            .writeTimeout(1,TimeUnit.DAYS)
                            .retryOnConnectionFailure(true)
                            ;
                    builder.addInterceptor(new AuthenticationInterceptor(username, password));
                    okHttpClient = builder.build();
                }
            }
        }
        return okHttpClient;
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
