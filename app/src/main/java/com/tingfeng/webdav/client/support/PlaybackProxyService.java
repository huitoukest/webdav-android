package com.tingfeng.webdav.client.support;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.tingfeng.webdav.client.controller.MainActivity;

/**
 * 本地流媒体代理前台服务：外部播放器（VLC）/投屏切到前台后，本 App 进入后台；
 * Android（尤其 ColorOS 等 ROM）会把缓存进程整体冻结（/proc 线程 wchan=do_freezer_trap），
 * 导致本地 HTTP 代理线程/OkHttp 全部停摆，播放器缓冲耗尽后卡死、seek 请求全部超时。
 * 播放期间以 mediaPlayback 前台服务保持进程活跃（不新增业务线程，仅系统通知常驻）。
 */
public class PlaybackProxyService extends Service {

    private static final String TAG = "PlaybackProxyService";
    private static final String CHANNEL_ID = "webdav_playback_proxy";
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "com.tingfeng.webdav.action.START_PROXY";
    private static final String ACTION_STOP = "com.tingfeng.webdav.action.STOP_PROXY";
    private static final String EXTRA_TITLE = "title";

    /**
     * 启动/刷新播放代理前台服务。必须在 App 仍处前台时调用（Android 12+ 后台启动 FGS 限制）。
     */
    public static void start(Context context, String fileName) {
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, PlaybackProxyService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_TITLE, fileName);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (Exception e) {
            Log.e(TAG, "启动播放代理前台服务失败", e);
        }
    }

    /** 停止播放代理前台服务（关闭播放弹窗/页面销毁时调用） */
    public static void stop(Context context) {
        try {
            Context app = context.getApplicationContext();
            app.stopService(new Intent(app, PlaybackProxyService.class));
        } catch (Exception e) {
            Log.w(TAG, "停止播放代理前台服务失败: " + e.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        Notification notification = buildNotification(title);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            Log.i(TAG, "播放代理前台服务已启动: " + title);
        } catch (Exception e) {
            // Android 14 前台服务类型/权限异常时记录日志并停止，避免崩溃
            Log.e(TAG, "startForeground 失败", e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopForegroundCompat();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification(String fileName) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "视频流代理", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("本地视频流代理运行中");
            nm.createNotificationChannel(channel);
        }

        Intent launch = new Intent(this, MainActivity.class);
        launch.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, launch, pendingFlags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("视频流代理运行中")
                .setContentText(fileName != null && !fileName.isEmpty() ? fileName : "本地播放/投屏服务")
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        return builder.build();
    }
}
