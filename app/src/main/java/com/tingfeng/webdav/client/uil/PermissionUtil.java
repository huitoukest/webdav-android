package com.tingfeng.webdav.client.uil;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

public class PermissionUtil {
    // 定义权限常量
    private static final int PERMISSION_REQUEST_CODE = 1;
    private static String[] PERMISSIONS_REQUIRED = new String[]{
            Manifest.permission.CHANGE_WIFI_MULTICAST_STATE,
            Manifest.permission.ACCESS_WIFI_STATE,
    };

    // 检查权限
    public static boolean hasPermissions(Context context) {
       return hasPermissions(context, PERMISSIONS_REQUIRED);
    }
    // 检查权限
    public static boolean hasPermissions(Context context, String... permissions) {
        for (String permission : permissions) {
            if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    // 请求权限
    public static void requestPermissions(Activity activity) {
        boolean shouldShowRequestPermissionRationale = false;
        for (String permission : PERMISSIONS_REQUIRED) {
            shouldShowRequestPermissionRationale = shouldShowRequestPermissionRationale || ActivityCompat.shouldShowRequestPermissionRationale(activity, permission);
        }
        if (shouldShowRequestPermissionRationale) {
            // 解释为什么需要这些权限
        }
        ActivityCompat.requestPermissions(activity, PERMISSIONS_REQUIRED, PERMISSION_REQUEST_CODE);
    }
}
