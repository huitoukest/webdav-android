package com.tingfeng.webdav.client.uil;

public class ContentTypeUtil {
    public static boolean isDirectory(String value){
        return value.contains("directory");
    }
    public static boolean isFile(String value){
        return !isDirectory(value);
    }
}
