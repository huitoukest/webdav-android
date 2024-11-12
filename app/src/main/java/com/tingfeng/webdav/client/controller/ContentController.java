package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.alibaba.fastjson.JSON;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.support.WebdavClientContext;
import com.tingfeng.webdav.client.uil.AppUtil;
import com.tingfeng.webdav.client.uil.DLNAUtil;
import com.tingfeng.webdav.client.uil.JsUtil;

import org.fourthline.cling.model.meta.Device;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.server.SimpleServer;

public class ContentController {
    private static ContentController INSTANCE;
    private WebdavClientContext webdavClientContext;
    private Activity activity;
    private WebView webView;
    private static SimpleServer simpleServer;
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
            JsUtil.clearSearch(activity, this.webView, false);
            AppUtil.executeInEventPool(() -> {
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
            JsUtil.endLoading(activity, webView);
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


    private AtomicBoolean dialogMod = new AtomicBoolean(false);
    @JavascriptInterface
    public void showPlay(String relativePath){
        dialogMod.set(true);
        this.activity.runOnUiThread((Runnable) () -> {
            AppUtil.executeInEventPool(() -> {
                String url = "error";
                List<String> deviceNames = Collections.emptyList();
                try {
                    //HttpServerInfo<SimpleServer> simpleServerHttpServerInfo = this.webdavClientContext.startServer(IpUtil.getWifiIp(activity),relativePath);
                    url = this.webdavClientContext.getPlayUrl(relativePath);
                    /*url = simpleServerHttpServerInfo.getUrl();
                    if(simpleServer != null) {
                        simpleServer.getRawServer().stop(2);
                    }*/
                    List<Device> currentDevices = DLNAUtil.getCurrentDevices(activity);
                    DLNAUtil.setDevicesConsumer(list -> {
                        activity.runOnUiThread(() -> {
                                List<String> finalDeviceNames = DLNAUtil.getDeviceNames(list);
                                webView.evaluateJavascript("javascript:renderDLNADevices(\'" + JSON.toJSONString(finalDeviceNames) + "\')", value -> {
                            });
                        });
                    });
                    //simpleServer = simpleServerHttpServerInfo.getServer();
                } catch (Exception e) {
                    e.printStackTrace();
                    url = e.getMessage();
                }finally {
                    String finalUrl = url;
                    List<String> finalDeviceNames = DLNAUtil.getDeviceNames(DLNAUtil.getCurrentDevices(activity));
                    String fileName = FileUtil.getName(relativePath);
                    activity.runOnUiThread(() -> {
                        webView.evaluateJavascript("javascript:renderDLNADevices(\'" + JSON.toJSONString(finalDeviceNames) + "\')", value -> {});
                        webView.evaluateJavascript("javascript:openPopup(\'" + finalUrl + "\',\'"+ fileName +"\',null)", value -> {});
                    });
                }
            });
        });
    }

    @JavascriptInterface
    public void pushToDevice(String deviceName,String url){
        this.activity.runOnUiThread(() -> {
            AppUtil.executeInEventPool(() -> {
                AtomicBoolean closed = new AtomicBoolean(false);
                JsUtil.startLoading(activity, webView);
                try{
                    List<Device> currentDevices = DLNAUtil.getCurrentDevices(activity);
                    Device device = DLNAUtil.findDeviceByName(currentDevices, deviceName);
                    DLNAUtil.push(device,url,isOk -> {
                        closed.set(true);
                        DLNAUtil.stopSearch(activity, false);
                        JsUtil.endLoading(activity, webView);
                    });
                }catch (Exception e){
                    e.printStackTrace();
                }finally {
                    long star = System.currentTimeMillis();
                    while ((System.currentTimeMillis() - star) < 10000 && !closed.get()){
                        ThreadUtil.sleep(200);
                    }
                    if(!closed.get()) {
                        JsUtil.endLoading(activity, webView);
                    }
                }
            });
        });
    }

    @JavascriptInterface
    public void closePlay(){
        this.activity.runOnUiThread((Runnable) () -> {
            JsUtil.startLoading(activity, webView);
            AppUtil.executeInEventPool(() -> {
                try{
                    if(simpleServer != null) {
                        simpleServer.getRawServer().stop(2);
                    }
                }finally {
                    dialogMod.set(false);
                    this.activity.runOnUiThread(() -> webView.evaluateJavascript("javascript:closePopup()", value -> {}));
                    JsUtil.endLoading(activity, webView);
                }
            });
        });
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

    private static long lastSearchInputChangeMills = System.currentTimeMillis();
    /**
     * 搜索内容
     * @param searchKey
     */
    @JavascriptInterface
    public void onSearchInputChange(String searchKey){
        long currentTime = System.currentTimeMillis();
        if(currentTime - lastSearchInputChangeMills > 1500){
            lastSearchInputChangeMills = currentTime;
            //立即执行
            List<RemoteFileInfo> list = null;
            try {
                JsUtil.startLoading(activity, webView);
                list = this.webdavClientContext.list();
            } catch (IOException e) {
                e.printStackTrace();
                JsUtil.endLoading(activity, webView);
            }
            if(null != list) {
                list = list.stream()
                        .filter(it -> it.getName().toUpperCase(Locale.ROOT).contains(Optional.ofNullable(searchKey)
                                .map(str -> str.toUpperCase(Locale.ROOT))
                                .orElse(""))
                        ).collect(Collectors.toList());
                List<RemoteFileInfo> finalList = list;
                this.activity.runOnUiThread((Runnable) () -> {
                    lastSearchInputChangeMills = 0;
                    // 只需要将第一种方法的loadUrl()换成下面该方法即可
                    webView.evaluateJavascript("javascript:renderContentData('" + JSON.toJSONString(finalList) + "')",
                            value -> {
                                //此处为 js 返回的结果
                                //ToastUtils.toast(WebViewActivity.this, value);
                                //这里返回 Android调用了JS的callJSReturnParams方法
                            });
                });
            }
        }else {
            lastSearchInputChangeMills = currentTime;
            //延迟等待
            AppUtil.executeInTaskPool(() -> {
                ThreadUtil.sleep(1500);
                onSearchInputChange(Optional.ofNullable(searchKey)
                        .orElse(""));
            });
        }
    }

    public boolean isRootPath(){
        return this.webdavClientContext.isRootPath();
    }

    public boolean isInPlayDialog(){
        return dialogMod.get();
    }

    public void listParent() {
        JsUtil.clearSearch(activity, this.webView, false);
        String currentPath = this.webdavClientContext.getCurrentPath();
        String parentPath = this.webdavClientContext.getParentPath(currentPath);
        JsUtil.startLoading(activity, this.webView);
        setCurrentPath(parentPath,true);
    }
}
