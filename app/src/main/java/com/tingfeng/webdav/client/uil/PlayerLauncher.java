package com.tingfeng.webdav.client.uil;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.widget.Toast;

import cn.hutool.core.io.FileUtil;

public class PlayerLauncher {

    private static final String VLC_PACKAGE = "org.videolan.vlc";
    private static final String VLC_BETA_PACKAGE = "org.videolan.vlc.betav7neon";

    public static boolean isVlcInstalled(Context context) {
        PackageManager pm = context.getPackageManager();
        try {
            pm.getPackageInfo(VLC_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            try {
                pm.getPackageInfo(VLC_BETA_PACKAGE, 0);
                return true;
            } catch (PackageManager.NameNotFoundException e2) {
                return false;
            }
        }
    }

    public static void play(Context context, String url, String displayName) {
        if (isVlcInstalled(context)) {
            Intent vlcIntent = new Intent(Intent.ACTION_VIEW);
            vlcIntent.setPackage(VLC_PACKAGE);
            vlcIntent.setDataAndType(Uri.parse(url), "video/*");
            vlcIntent.putExtra("title", displayName);
            vlcIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(vlcIntent);
                return;
            } catch (Exception ignored) {}
        }
        Toast.makeText(context, "请安装 VLC 播放器", Toast.LENGTH_LONG).show();
    }

    /**
     * 按文件扩展名推断 MIME 类型，由系统选择支持的 App 打开：
     * mp3→音频播放器、mp4/mkv/av1→视频播放器、txt→文本查看器等。
     * 无 App 可处理时：视频/音频类回退 VLC，其他类型提示。
     * @param context
     * @param url
     * @param displayName
     */
    public static void playByType(Context context, String url, String displayName) {
        String ext = FileUtil.extName(url);
        String mime = MimeType.getTypeByPath(url, null);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (mime != null && !mime.isEmpty()) {
            intent.setDataAndType(Uri.parse(url), mime);
        } else {
            intent.setData(Uri.parse(url));
        }
        try {
            context.startActivity(intent);
            return;
        } catch (Exception ignored) {
            // 无 App 处理该类型
        }
        // 视频/音频类：回退 VLC（分类判断覆盖 rm/rmvb 等非 video/ 前缀封装）
        if (MimeType.isVideo(ext) || MimeType.isAudio(ext)) {
            play(context, url, displayName);
        } else {
            Toast.makeText(context, "没有应用可以打开该文件类型", Toast.LENGTH_LONG).show();
        }
    }

}
