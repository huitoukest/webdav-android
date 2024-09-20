package com.tingfeng.webdav.client.bean;

import lombok.Data;

@Data
public class WebdavConfig {
    private String userName;
    private String password;
    private String baseUrl = "https://webdav-xxxxx.pd1.123pan.cn/webdav";
    private Integer cacheExpireSeconds = 180 * 24 * 3600;
}
