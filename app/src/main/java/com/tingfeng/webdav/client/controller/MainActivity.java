package com.tingfeng.webdav.client.controller;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.alibaba.fastjson.JSON;
import com.tingfeng.util.java.base.common.utils.ObjectUtils;
import com.tingfeng.webdav.R;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.uil.ConfigUtil;
import com.tingfeng.webdav.client.uil.DLNAUtil;
import com.tingfeng.webdav.client.uil.PermissionUtil;

import org.fourthline.cling.android.FixedAndroidLogHandler;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

public class MainActivity extends Activity {

    private static WebView myWebView;
    private static WebdavConfig webdavConfig;

    @SuppressLint("JavascriptInterface")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        myWebView = findViewById(R.id.mainWebView);

        WebSettings settings = myWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        myWebView.setWebViewClient(new WebViewClient(){
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if(!url.startsWith("http://") && !url.startsWith("https://")){
                    return false;
                }
                // 创建一个Intent，设置其动作为查看（android.intent.action.VIEW）
                Intent intent = new Intent();
                intent.setAction("android.intent.action.VIEW");
                Uri contentUrl = Uri.parse(url);
                String type = "video/*";
                if(Arrays.asList("mp4","mkv","av1","av1","mov","ts","flv").stream().anyMatch(it -> url.endsWith(it))){
                    type = "video/*";
                }else if(Arrays.asList("mp3","aac","ogg","wma").stream().anyMatch(it -> url.endsWith(it))){
                    type = "audio/*";
                }
                intent.setDataAndType(contentUrl,type);
                //intent.setData(contentUrl/*,type*/);
                // 启动Activity，这将导致系统选择一个应用来打开URL，通常是浏览器
                startActivity(intent);
                return true; // 返回true表示已经处理了该请求，不再让WebView加载URL
            }
        });
        //API 17以前addJavascriptInterface的直接添加; api17之后需要添加注解，否则addJavascriptInterface方法会失效。
        myWebView.addJavascriptInterface(this, "loginApi");
        myWebView.clearCache(true);
        myWebView.loadUrl("file:///android_asset/page/index.html");

        if (!PermissionUtil.hasPermissions(getApplicationContext())) {
            PermissionUtil.requestPermissions(this);
        }
        org.seamless.util.logging.LoggingUtil.resetRootHandler(
                new FixedAndroidLogHandler()
        );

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
            return "{}";
        }
        return JSON.toJSONString(webdavConfig);
    }

    @JavascriptInterface
    public void saveConfig(String userName,String password,String baseUrl,String providerName) {
        if(ObjectUtils.isAnyEmpty(userName, password, baseUrl)){
            Toast.makeText(this, "账号、密码、基础url不能为空", Toast.LENGTH_SHORT).show();
        }
        try {
            File data = this.getFilesDir();
            webdavConfig = new WebdavConfig();
            webdavConfig.setUserName(userName);
            webdavConfig.setPassword(password);
            webdavConfig.setBaseUrl(baseUrl);
            webdavConfig.setProviderName(providerName);
            ConfigUtil.saveConfig(webdavConfig, data.getAbsolutePath());
            this.runOnUiThread(() -> {
                ContentController contentController = ContentController.getInstance(this, myWebView);
                MainActivity.setJaaInterface(contentController, "contentApi");
                contentController.setWebConfig(webdavConfig);
            });
        }catch (Exception e){
            e.printStackTrace();
            Toast.makeText(this, "配置异常/账号错误", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        DLNAUtil.stopSearch(this, true);
        //System.exit(0);
    }

    AtomicLong lastBackTime = new AtomicLong(System.currentTimeMillis());
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        //如果是根目录,1s内点击双击返回则表示直接退出
        //否则为返回上一页
        if ((keyCode == KeyEvent.KEYCODE_BACK) && myWebView.canGoBack()) {
            if (myWebView.getUrl().endsWith("content.html")) {
                ContentController instance = ContentController.getInstance(this, myWebView);
                if (instance.isInPlayDialog()) {
                    return true;
                }
                if(instance.isRootPath()){
                    if(System.currentTimeMillis() - lastBackTime.get() > 800){
                        Toast.makeText(getApplicationContext(), "双击退出",Toast.LENGTH_SHORT).show();
                        lastBackTime.set(System.currentTimeMillis());
                        return true;
                    }else {
                        return super.onKeyDown(keyCode, event);
                    }
                }else {
                    instance.listParent();
                    return true;
                }
            }
        }
        //myWebView.goBack(); // 后退
        return super.onKeyDown(keyCode, event);
    }
}