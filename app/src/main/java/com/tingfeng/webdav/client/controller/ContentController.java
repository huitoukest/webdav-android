package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.alibaba.fastjson.JSON;
import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.support.WebdavClientContext;
import com.tingfeng.webdav.client.uil.AppUtil;
import com.tingfeng.webdav.client.uil.DLNAUtil;
import com.tingfeng.webdav.client.uil.IpUtil;
import com.tingfeng.webdav.client.uil.JsUtil;
import com.tingfeng.webdav.client.uil.PlayerLauncher;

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
                webView.evaluateJavascript("javascript:renderContentData(" + JSON.toJSONString(finalList) + ")",
                        value -> {
                            //此处为 js 返回的结果
                            //ToastUtils.toast(WebViewActivity.this, value);
                            //这里返回 Android调用了JS的callJSReturnParams方法
                        });
            });
        }
    }


    private AtomicBoolean dialogMod = new AtomicBoolean(false);

    private static String escapeJsString(String s) {
        return s.replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    @JavascriptInterface
    public void showPlay(String relativePath){
        dialogMod.set(true);
        String fileName = FileUtil.getName(relativePath);

        // 先清理旧弹框
        activity.runOnUiThread(() ->
            webView.evaluateJavascript("javascript:closePopup()", value -> {})
        );

        // Phase 1: 立即弹出 loading 弹框
        activity.runOnUiThread(() -> {
            String safeFileName = "'" + escapeJsString(fileName) + "'";
            webView.evaluateJavascript("javascript:openPopupLoading(" + safeFileName + ")", value -> {});
        });

        // Phase 2: 后台获取 URL + 启动服务器
        AppUtil.executeInEventPool(() -> {
            String remoteUrl = "error";
            String localUrl = null;
            try {
                remoteUrl = this.webdavClientContext.getPlayUrl(relativePath);
                DLNAUtil.getCurrentDevices(activity);
                HttpServerInfo<SimpleServer> serverInfo = this.webdavClientContext.startServer(
                        IpUtil.getWifiIp(activity), relativePath);
                if (serverInfo != null) {
                    localUrl = serverInfo.getUrl();
                }
            } catch (Exception e) {
                e.printStackTrace();
                remoteUrl = e.getMessage();
            }finally {
                String finalRemoteUrl = remoteUrl;
                String finalLocalUrl = localUrl;
                List<String> finalDeviceNames = DLNAUtil.getDeviceNames(DLNAUtil.getCurrentDevices(activity));
                activity.runOnUiThread(() -> {
                    String safeRemoteUrl = JSON.toJSONString(finalRemoteUrl);
                    String safeDevices = JSON.toJSONString(finalDeviceNames);
                    String safeFileName = "'" + escapeJsString(fileName) + "'";
                    String safeLocalUrlStr = (finalLocalUrl != null && !finalLocalUrl.isEmpty())
                            ? "'" + escapeJsString(finalLocalUrl) + "'" : "null";
                    webView.evaluateJavascript("javascript:renderDLNADevices(" + safeDevices + ")", value -> {});
                    webView.evaluateJavascript("javascript:openPopup(" + safeRemoteUrl + "," + safeFileName + "," + safeLocalUrlStr + ")", value -> {});
                });
            }
        });
    }

    @JavascriptInterface
    public void playLocal(String url, String fileName) {
        this.activity.runOnUiThread(() -> {
            dialogMod.set(false);
            PlayerLauncher.playLocal(activity, url, fileName);
        });
    }

    @JavascriptInterface
    public void pushToDevice(String deviceName, String url, String fileName){
        this.activity.runOnUiThread(() -> {
            AppUtil.executeInEventPool(() -> {
                AtomicBoolean closed = new AtomicBoolean(false);
                JsUtil.startLoading(activity, webView);
                try{
                    List<Device> currentDevices = DLNAUtil.getCurrentDevices(activity);
                    Device device = DLNAUtil.findDeviceByName(currentDevices, deviceName);
                    DLNAUtil.push(device, url, fileName, isOk -> {
                        closed.set(true);
                        DLNAUtil.stopSearch(activity, false);
                        JsUtil.endLoading(activity, webView);
                        activity.runOnUiThread(() ->
                            webView.evaluateJavascript("javascript:onCastResult(" + isOk + ")", value -> {})
                        );
                    });
                }catch (Exception e){
                    e.printStackTrace();
                    activity.runOnUiThread(() ->
                        webView.evaluateJavascript("javascript:onCastResult(false)", value -> {})
                    );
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
                } finally {
                    dialogMod.set(false);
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

    @JavascriptInterface
    public void onSearchInputChange(String searchKey){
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
