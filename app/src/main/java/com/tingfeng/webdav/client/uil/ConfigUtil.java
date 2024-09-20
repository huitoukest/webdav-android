package com.tingfeng.webdav.client.uil;

import com.alibaba.fastjson.JSON;
import com.tingfeng.webdav.client.bean.WebdavConfig;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;

public class ConfigUtil {
    /**
     * 读取配置
     * @return
     */
    public static WebdavConfig readConfig(String dir) throws IOException {
        File file = Paths.get(dir + "/config.properties").toFile();
        if(file.exists()) {
            String content = FileUtil.readString(file, "UTF-8");
            if(StrUtil.isNotBlank(content)){
                return JSON.parseObject(content, WebdavConfig.class);
            }
        }
        return null;
    }

    public static void saveConfig(WebdavConfig webdavConfig,String dir) {
        String path = dir + "/config.properties";
        FileUtil.writeBytes(JSON.toJSONString(webdavConfig).getBytes(StandardCharsets.UTF_8),path);
    }
}
