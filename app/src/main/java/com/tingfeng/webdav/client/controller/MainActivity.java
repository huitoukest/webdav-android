package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.example.client.R;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.support.WebdavClientContext;
import com.tingfeng.webdav.client.uil.ConfigUtil;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        WebView myWebView = (WebView) findViewById(R.id.mainWebView);

        WebSettings settings = myWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        myWebView.setWebViewClient(new WebViewClient());
        myWebView.loadUrl("file:android_asset/page/index.html");
    }

    private void checkConfig(String userName,String password) {
        try {
            WebdavConfig webdavConfig = ConfigUtil.readConfig();
            WebdavClientContext.setWebdavConfig(webdavConfig);
        }catch (Exception e){
            Toast.makeText(this, "配置异常/账号错误", Toast.LENGTH_SHORT).show();
        }
    }


}