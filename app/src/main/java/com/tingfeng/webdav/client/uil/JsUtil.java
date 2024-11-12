package com.tingfeng.webdav.client.uil;

import android.app.Activity;
import android.webkit.WebView;

import com.tingfeng.util.java.base.common.utils.RegExpUtils;

import java.util.Arrays;

/**
 * js 调用相关
 */
public class JsUtil {
    /**
     * 回调js的函数
     * @param activity
     * @param webView
     * @param flag
     * @param params 支持数字或者字符串两种类型
     */
    public static void callByFlag(Activity activity, WebView webView,String flag,Object... params){
        StringBuffer paramStr = new StringBuffer();
        paramStr.append("\'");
        paramStr.append(flag);
        paramStr.append("\'");
        Arrays.asList(params).forEach(it -> {
            String value = it.toString();
            if(RegExpUtils.isIntegerNumber(value) || RegExpUtils.isFloatNumber(value)){
                paramStr.append(",");
                paramStr.append(value);
            }else {
                paramStr.append(",\'");
                paramStr.append(value);
                paramStr.append("\'");
            }
        });
        activity.runOnUiThread(() -> {
            webView.evaluateJavascript("javascript:callByFlag("  + paramStr + ")", value -> {});
        });
    }

    public static void endLoading(Activity activity, WebView webView){
        activity.runOnUiThread(() -> {
            webView.evaluateJavascript("javascript:endLoading()",value -> {});
        });
    }

    public static void startLoading(Activity activity, WebView webView){
        activity.runOnUiThread(() -> {
            webView.evaluateJavascript("javascript:startLoading()",value -> {});
        });
    }

    public static void clearSearch(Activity activity, WebView webView,boolean refresh){
        activity.runOnUiThread(() -> {
            webView.evaluateJavascript(String.format("javascript:clearSearch(%s)", refresh),value -> {});
        });
    }
}