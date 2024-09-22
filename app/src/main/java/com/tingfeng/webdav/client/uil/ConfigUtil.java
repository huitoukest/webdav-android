package com.tingfeng.webdav.client.uil;

import android.util.Log;

import com.alibaba.fastjson.JSON;
import com.tingfeng.webdav.client.bean.WebdavConfig;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Arrays;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.crypto.symmetric.AES;

public class ConfigUtil {

    private static String ascKey = "userName1234567894654987564654654987";

    /**
     * 读取配置
     * @return
     */
    public static WebdavConfig readConfig(String dir) throws IOException {
        File file = Paths.get(dir + "/config.properties").toFile();
        if(file.exists()) {
            byte[] contentBytes = FileUtil.readBytes(file);
            AES aes = SecureUtil.aes(getAesKeyByUserName(ascKey));
            try {
                byte[] decrypt = aes.decrypt(contentBytes);
                String content = new String(decrypt, StandardCharsets.UTF_8);
                if (StrUtil.isNotBlank(content)) {
                    return JSON.parseObject(content, WebdavConfig.class);
                }
            }catch (Exception e){
                Log.w("readWebdavConfigError",e);
            }
        }
        return null;
    }

    public static void saveConfig(WebdavConfig webdavConfig,String dir) {
        String path = dir + "/config.properties";
        AES aes = SecureUtil.aes(getAesKeyByUserName(ascKey));
        byte[] bytes = JSON.toJSONString(webdavConfig).getBytes(StandardCharsets.UTF_8);
        FileUtil.writeBytes(aes.encrypt(bytes),path);
    }

    public static byte[] getAesKeyByUserName(String name){
        name = StrUtil.padAfter(name,32,"asd");
        byte[] bytes = name.getBytes(StandardCharsets.ISO_8859_1);
        return Arrays.copyOf(bytes, 32);
    }
}
