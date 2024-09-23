package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.alibaba.fastjson.JSON;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.support.WebdavClientContext;
import com.tingfeng.webdav.client.uil.AppUtil;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.hutool.core.thread.ThreadUtil;

public class ContentController {
    private static ContentController INSTANCE;
    private WebdavClientContext webdavClientContext;
    private Activity activity;
    private WebView webView;
    private ContentController(){
    }

    public static ContentController getInstance(Activity activity, WebView webView){
        if(INSTANCE == null){
            INSTANCE  = new ContentController();
            INSTANCE.activity = activity;
            INSTANCE.webView = webView;
        }
        return INSTANCE;
    }

    public void setWebConfig(WebdavConfig  webdavConfig){
        File filesDir = activity.getFilesDir();
        this.webdavClientContext = new WebdavClientContext(webdavConfig,filesDir.getAbsolutePath());
    }

    /**
     * 列出当前目录的数据
     * @return
     */
    @JavascriptInterface
    public void list() throws IOException {
        this.activity.runOnUiThread((Runnable) () -> {
            AppUtil.execute(() -> {
                updateListView();
            });
        });
    }

    private void updateListView(){
        List<RemoteFileInfo> list = null;
        try {
            list = this.webdavClientContext.list();
        } catch (IOException e) {
            e.printStackTrace();
            webView.evaluateJavascript("javascript:endLoading()",value -> {});
        }
        if(null != list) {
            List<RemoteFileInfo> finalList = list;
            this.activity.runOnUiThread((Runnable) () -> {
                // 只需要将第一种方法的loadUrl()换成下面该方法即可
                webView.evaluateJavascript("javascript:renderContentData('" + JSON.toJSONString(finalList) + "')",
                        value -> {
                            //此处为 js 返回的结果
                            //ToastUtils.toast(WebViewActivity.this, value);
                            //这里返回 Android调用了JS的callJSReturnParams方法
                        });
            });
        }
    }



    /**
     * 刷新数据
     * 清理缓存,从源头重新读取数据
     * @param relativePath
     * @throws IOException
     */
    @JavascriptInterface
    public void refresh(String relativePath) throws IOException {
        this.activity.runOnUiThread((Runnable) () -> {
            this.webdavClientContext.cleanCache(relativePath);
            if(this.webdavClientContext.getCurrentPath().endsWith(relativePath)) {
                try {
                    list();
                } catch (IOException e) {
                    e.printStackTrace();
                    webView.evaluateJavascript("javascript:endLoading()",value -> {});
                }
            }else{
                webView.evaluateJavascript("javascript:endLoading()",value -> {});
            }
        });
    }

    /**
     * 设置选中的目录
     * @param relativePath
     * @param isDir
     */
    @JavascriptInterface
    public void setCurrentPath(String relativePath,boolean isDir) {
        this.activity.runOnUiThread((Runnable) () -> {
            this.webdavClientContext.setCurrentPath(relativePath, isDir);
            if(isDir) {
                try {
                    list();
                } catch (IOException e) {
                    e.printStackTrace();
                    webView.evaluateJavascript("javascript:endLoading()",value -> {});
                }
            }else {
                webView.evaluateJavascript("javascript:endLoading()",value -> {});
            }
        });
    }


}
