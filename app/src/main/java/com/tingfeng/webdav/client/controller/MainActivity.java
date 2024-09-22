package com.tingfeng.webdav.client.controller;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.os.Bundle;
import android.os.StrictMode;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.alibaba.fastjson.JSON;
import com.example.client.R;
import com.tingfeng.util.java.base.common.utils.ObjectUtils;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.uil.ConfigUtil;

import java.io.File;
import java.io.IOException;

public class MainActivity extends Activity {

    private static WebView myWebView;
    private static WebdavConfig webdavConfig;

    @SuppressLint("JavascriptInterface")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        myWebView = (WebView) findViewById(R.id.mainWebView);

        WebSettings settings = myWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        myWebView.setWebViewClient(new WebViewClient());
        //API 17以前addJavascriptInterface的直接添加; api17之后需要添加注解，否则addJavascriptInterface方法会失效。
        myWebView.addJavascriptInterface(this, "loginApi");
        myWebView.loadUrl("file:android_asset/page/index.html");
        //防止阻塞UI的设置
        StrictMode.ThreadPolicy old = StrictMode.getThreadPolicy();
        StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder(old)
                .permitDiskWrites()
                .build());
        //doSomethingWriteToDisk();
        StrictMode.setThreadPolicy(old);
    }

    @SuppressLint("JavascriptInterface")
    public static void setJaaInterface(Object obj, String name){
        myWebView.addJavascriptInterface(obj, name);
    }

    @JavascriptInterface
    public String readConfig() throws IOException {
        File data = this.getFilesDir();
        webdavConfig = ConfigUtil.readConfig(data.getAbsolutePath());
        if(webdavConfig == null){
            return "";
        }
        return JSON.toJSONString(webdavConfig);
    }

    @JavascriptInterface
    public void saveConfig(String userName,String password,String baseUrl) {
        if(ObjectUtils.isAnyEmpty(userName, password, baseUrl)){
            Toast.makeText(this, "账号、密码、基础url不能为空", Toast.LENGTH_SHORT).show();
        }
        try {
            File data = this.getFilesDir();
            webdavConfig = ConfigUtil.readConfig(data.getAbsolutePath());
            webdavConfig = new WebdavConfig();
            webdavConfig.setUserName(userName);
            webdavConfig.setPassword(password);
            webdavConfig.setBaseUrl(baseUrl);
            ConfigUtil.saveConfig(webdavConfig, data.getAbsolutePath());
            //初始化更多javaScript接口
            this.runOnUiThread((Runnable) () -> {
                ContentController contentController = ContentController.getInstance(this, myWebView);
                MainActivity.setJaaInterface(contentController, "contentApi");
                contentController.setWebConfig(webdavConfig);
            });
        }catch (Exception e){
            e.printStackTrace();
            Toast.makeText(this, "配置异常/账号错误", Toast.LENGTH_SHORT).show();
        }
    }



}