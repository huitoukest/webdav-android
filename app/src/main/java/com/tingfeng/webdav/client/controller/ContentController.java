package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.support.PlaybackProxyService;
import com.tingfeng.webdav.client.support.WebdavClientContext;
import com.tingfeng.webdav.client.uil.AppUtil;
import com.tingfeng.webdav.client.uil.DLNAUtil;
import com.tingfeng.webdav.client.uil.IpUtil;
import com.tingfeng.webdav.client.uil.PlayerLauncher;

import org.fourthline.cling.model.meta.Device;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.http.server.SimpleServer;

public class ContentController {

    /**
     * 内容页 UI 回调，所有回调均在主线程执行（由 UiThreadCallback 统一保证）
     */
    public interface ContentCallback {
        void onListReady(List<RemoteFileInfo> list);

        void onListError(String error);

        void onLoading(boolean loading);

        void onPlayPreparing(String fileName);

        void onPlayReady(String remoteUrl, String fileName, String localUrl);

        void onDevicesChanged(List<String> deviceNames);

        void onCastResult(boolean success);
    }

    /**
     * 回调主线程分发器：所有回调统一经由 runOnUiThread 切到主线程执行，
     * 从架构上杜绝跨线程 UI 操作（CalledFromWrongThreadException）
     */
    static class UiThreadCallback implements ContentCallback {
        private final Activity activity;
        private final ContentCallback delegate;

        UiThreadCallback(Activity activity, ContentCallback delegate) {
            this.activity = activity;
            this.delegate = delegate;
        }

        @Override
        public void onListReady(List<RemoteFileInfo> list) {
            activity.runOnUiThread(() -> delegate.onListReady(list));
        }

        @Override
        public void onListError(String error) {
            activity.runOnUiThread(() -> delegate.onListError(error));
        }

        @Override
        public void onLoading(boolean loading) {
            activity.runOnUiThread(() -> delegate.onLoading(loading));
        }

        @Override
        public void onPlayPreparing(String fileName) {
            activity.runOnUiThread(() -> delegate.onPlayPreparing(fileName));
        }

        @Override
        public void onPlayReady(String remoteUrl, String fileName, String localUrl) {
            activity.runOnUiThread(() -> delegate.onPlayReady(remoteUrl, fileName, localUrl));
        }

        @Override
        public void onDevicesChanged(List<String> deviceNames) {
            activity.runOnUiThread(() -> delegate.onDevicesChanged(deviceNames));
        }

        @Override
        public void onCastResult(boolean success) {
            activity.runOnUiThread(() -> delegate.onCastResult(success));
        }
    }

    private static final long DEVICE_REFRESH_INTERVAL = 2000L;

    private static ContentController INSTANCE;
    private WebdavClientContext webdavClientContext;
    private Activity activity;
    private UiThreadCallback uiCallback;
    private SimpleServer simpleServer;
    private final Handler deviceRefreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable deviceRefreshTask = new Runnable() {
        @Override
        public void run() {
            // 显式节流：投屏期间不提交设备刷新（替代原事件池 DiscardPolicy 隐式丢弃）
            if(!isCasting){
                refreshDevices();
            }
            deviceRefreshHandler.postDelayed(this, DEVICE_REFRESH_INTERVAL);
        }
    };
    /** 投屏进行中标志（显式节流 + 状态机） */
    private volatile boolean isCasting = false;

    private ContentController(){
    }

    public static ContentController getInstance(Activity activity, ContentCallback callback){
        if(INSTANCE == null){
            INSTANCE = new ContentController();
            INSTANCE.activity = activity;
        }
        INSTANCE.uiCallback = new UiThreadCallback(activity, callback);
        return INSTANCE;
    }

    public void setWebConfig(WebdavConfig  webdavConfig){
        File filesDir = activity.getFilesDir();
        this.webdavClientContext = new WebdavClientContext(webdavConfig,filesDir.getAbsolutePath());
    }

    /**
     * 登录时校验账号密码：真实请求 WebDAV 服务验证凭据
     * 轻量校验：不写缓存、不改路径，失败时抛出 IOException
     */
    public void verifyLogin() throws IOException {
        this.webdavClientContext.verifyLogin();
    }

    /**
     * 列出当前目录的数据
     */
    public void list() {
        uiCallback.onLoading(true);
        AppUtil.executeInListPool(() -> {
            updateListView();
        });
    }

    private void updateListView(){
        List<RemoteFileInfo> list = null;
        try {
            list = this.webdavClientContext.list();
        } catch (IOException e) {
            e.printStackTrace();
            uiCallback.onListError(e.getMessage());
            return;
        }
        if(null != list) {
            uiCallback.onListReady(list);
        }else {
            uiCallback.onLoading(false);
        }
    }

    private AtomicBoolean dialogMod = new AtomicBoolean(false);

    /**
     * 打开播放弹窗：先进入 loading 态，后台获取 URL 并启动流媒体服务器
     * @param relativePath
     */
    public void showPlay(String relativePath){
        dialogMod.set(true);
        String fileName = FileUtil.getName(relativePath);
        uiCallback.onPlayPreparing(fileName);
        AppUtil.executeInPlayPool(() -> {
            // 设置设备发现回调，弹窗打开后实时接收发现的设备
            DLNAUtil.setDevicesConsumer(updatedDevices -> uiCallback.onDevicesChanged(DLNAUtil.getDeviceNames(updatedDevices)));
            // 启动 2s 设备轮询（isCasting 显式节流）
            startDeviceRefresh();
            long playStart = System.currentTimeMillis();
            String remoteUrl = "error";
            String localUrl = null;
            try {
                long stageStart = System.currentTimeMillis();
                remoteUrl = this.webdavClientContext.getPlayUrl(relativePath);
                Log.i("showPlay", "getPlayUrl 耗时=" + (System.currentTimeMillis() - stageStart) + "ms");
                DLNAUtil.getCurrentDevices(activity);
                // 关闭旧 server，释放端口，防止端口冲突
                if (simpleServer != null) {
                    try {
                        simpleServer.getRawServer().stop(1);
                    } catch (Exception ignored) {
                    }
                    simpleServer = null;
                }
                // 旧播放会话的前台服务先停掉，新 server 就绪后再重新启动
                PlaybackProxyService.stop(activity);
                stageStart = System.currentTimeMillis();
                HttpServerInfo<SimpleServer> serverInfo = this.webdavClientContext.startServer(
                        IpUtil.getWifiIp(activity), relativePath);
                Log.i("showPlay", "startServer 耗时=" + (System.currentTimeMillis() - stageStart) + "ms"
                        + (serverInfo != null ? ", url=" + serverInfo.getUrl() : ", 返回 null 需索引补偿"));
                if (serverInfo != null) {
                    localUrl = serverInfo.getUrl();
                    // 将新 server 赋值给实例字段，供 closePlay 正确关闭
                    simpleServer = serverInfo.getServer();
                } else {
                    // 索引补偿：刷新索引后重试一次
                    this.webdavClientContext.refreshIndex(relativePath);
                    stageStart = System.currentTimeMillis();
                    HttpServerInfo<SimpleServer> retryInfo = this.webdavClientContext.startServer(
                            IpUtil.getWifiIp(activity), relativePath);
                    Log.i("showPlay", "索引补偿后 startServer 耗时=" + (System.currentTimeMillis() - stageStart) + "ms"
                            + (retryInfo != null ? ", url=" + retryInfo.getUrl() : ", 仍失败"));
                    if (retryInfo != null) {
                        localUrl = retryInfo.getUrl();
                        simpleServer = retryInfo.getServer();
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
                // 仅当 getPlayUrl 失败（remoteUrl 仍为默认值）时才覆盖，避免已成功获取的 remoteUrl 被异常消息污染
                if ("error".equals(remoteUrl)) {
                    remoteUrl = e.getMessage();
                }
                // 异常降级：确保 server 状态干净
                if (simpleServer != null) {
                    try { simpleServer.getRawServer().stop(1); } catch (Exception ignored) {}
                    simpleServer = null;
                }
            } finally {
                String finalRemoteUrl = remoteUrl;
                String finalLocalUrl = localUrl;
                if (finalLocalUrl != null) {
                    // 本地代理已就绪：启动 mediaPlayback 前台服务，避免外部播放器前台时本进程被冻结
                    PlaybackProxyService.start(activity, fileName);
                }
                List<String> finalDeviceNames = DLNAUtil.getDeviceNames(DLNAUtil.getCurrentDevices(activity));
                Log.i("showPlay", "弹窗就绪, 总耗时=" + (System.currentTimeMillis() - playStart)
                        + "ms, remoteUrl=" + finalRemoteUrl + ", localUrl=" + finalLocalUrl
                        + ", 设备数=" + finalDeviceNames.size());
                uiCallback.onDevicesChanged(finalDeviceNames);
                uiCallback.onPlayReady(finalRemoteUrl, fileName, finalLocalUrl);
            }
        });
    }

    /**
     * 本地网络播放（保留接口，原 HTML 无对应按钮）
     * @param url
     * @param fileName
     */
    public void playLocal(String url, String fileName) {
        this.activity.runOnUiThread(() -> {
            PlayerLauncher.play(activity, url, fileName);
        });
    }

    /**
     * 投屏到指定设备（播放池串行，isCasting 显式节流设备轮询）
     * @param deviceName
     * @param url
     * @param fileName
     */
    public void pushToDevice(String deviceName, String url, String fileName){
        AppUtil.executeInPlayPool(() -> {
            AtomicBoolean closed = new AtomicBoolean(false);
            isCasting = true;
            uiCallback.onLoading(true);
            try{
                List<Device> currentDevices = DLNAUtil.getCurrentDevices(activity);
                Device device = DLNAUtil.findDeviceByName(currentDevices, deviceName);
                DLNAUtil.push(device, url, fileName, isOk -> {
                    closed.set(true);
                    isCasting = false;
                    DLNAUtil.stopSearch(activity, false);
                    uiCallback.onLoading(false);
                    uiCallback.onCastResult(isOk);
                });
            }catch (Exception e){
                e.printStackTrace();
                closed.set(true);
                isCasting = false;
                uiCallback.onLoading(false);
                uiCallback.onCastResult(false);
            }finally {
                long star = System.currentTimeMillis();
                while ((System.currentTimeMillis() - star) < 10000 && !closed.get()){
                    ThreadUtil.sleep(200);
                }
                if(!closed.get()) {
                    isCasting = false;
                    uiCallback.onLoading(false);
                }
            }
        });
    }

    public void refreshDevices(){
        AppUtil.executeInPlayPool(() -> {
            List<Device> devices = DLNAUtil.getCurrentDevices(activity);
            List<String> deviceNames = DLNAUtil.getDeviceNames(devices);
            uiCallback.onDevicesChanged(deviceNames);
        });
    }

    private void startDeviceRefresh(){
        deviceRefreshHandler.removeCallbacks(deviceRefreshTask);
        deviceRefreshHandler.postDelayed(deviceRefreshTask, DEVICE_REFRESH_INTERVAL);
    }

    private void stopDeviceRefresh(){
        deviceRefreshHandler.removeCallbacks(deviceRefreshTask);
    }

    public void closePlay(){
        // dialogMod fence: 防止重复调用，避免快速点击时多次执行
        if (!dialogMod.getAndSet(false)) {
            return;
        }
        // 清理 consumer，避免泄漏
        DLNAUtil.setDevicesConsumer(null);
        // 停止设备轮询
        stopDeviceRefresh();
        // 异步后台停服，不阻塞 UI，不显示 loading
        AppUtil.executeInPlayPool(() -> {
            PlaybackProxyService.stop(activity);
            try{
                if(simpleServer != null) {
                    simpleServer.getRawServer().stop(1);
                    simpleServer = null;
                }
            } catch (Exception e) {
                Log.e("closePlay", "stop server error", e);
                simpleServer = null;
            }
            // close 链路：server 停止后关闭当前流缓存代理（释放 CacheCleanupTask 引用计数）
            if (webdavClientContext != null) {
                webdavClientContext.closeStreamProxy();
            }
        });
    }

    /**
     * 页面销毁兜底清理：停止设备轮询、清理设备回调、关闭流媒体服务器
     * 不走 dialogMod fence，供 onDestroy 调用
     */
    public void cleanup(){
        DLNAUtil.setDevicesConsumer(null);
        stopDeviceRefresh();
        AppUtil.executeInPlayPool(() -> {
            PlaybackProxyService.stop(activity);
            try{
                if(simpleServer != null) {
                    simpleServer.getRawServer().stop(1);
                    simpleServer = null;
                }
            } catch (Exception e) {
                Log.e("cleanup", "stop server error", e);
                simpleServer = null;
            }
            // close 链路兜底：关闭当前流缓存代理（释放 CacheCleanupTask 引用计数）
            if (webdavClientContext != null) {
                webdavClientContext.closeStreamProxy();
            }
        });
    }

    /**
     * 刷新数据：强制重新拉取当前列表（清理缓存后从源头重读）
     * 目标目录缓存同步清理，下次进入该目录也是新数据
     * @param relativePath
     */
    public void refresh(String relativePath) {
        if(relativePath == null) return;
        uiCallback.onLoading(true);
        AppUtil.executeInListPool(() -> {
            webdavClientContext.cleanListCache(relativePath);
            webdavClientContext.cleanCache(relativePath);
            webdavClientContext.cleanListCache(webdavClientContext.getCurrentPath());
            updateListView();
        });
    }

    /**
     * 设置选中的目录（列表池串行，保证路径状态机顺序）
     * @param relativePath
     * @param isDir
     */
    public void setCurrentPath(String relativePath,boolean isDir) {
        AppUtil.executeInListPool(() -> {
            this.webdavClientContext.setCurrentPath(relativePath, isDir);
            if(isDir) {
                list();
            }
        });
    }

    public boolean isRootPath(){
        return this.webdavClientContext.isRootPath();
    }

    public boolean isInPlayDialog(){
        return dialogMod.get();
    }

    public void listParent() {
        String currentPath = this.webdavClientContext.getCurrentPath();
        String parentPath = this.webdavClientContext.getParentPath(currentPath);
        setCurrentPath(parentPath,true);
    }
}
