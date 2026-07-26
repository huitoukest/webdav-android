package com.tingfeng.webdav.client.uil;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.widget.Toast;

import com.tingfeng.webdav.client.controller.VideoPlayerActivity;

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

    public static void playLocal(Context context, String url, String displayName) {
        Intent intent = new Intent(context, VideoPlayerActivity.class);
        intent.putExtra("videoUrl", url);
        intent.putExtra("displayName", displayName);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }
}
