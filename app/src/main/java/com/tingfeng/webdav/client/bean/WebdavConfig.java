package com.tingfeng.webdav.client.bean;

public class WebdavConfig {
    private String userName;
    private String password;
    private String baseUrl = "https://webdav-xxxxx.pd1.123pan.cn/webdav";
    private Integer cacheExpireSeconds = 180 * 24 * 3600;

    public String getUserName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public Integer getCacheExpireSeconds() {
        return cacheExpireSeconds;
    }

    public void setCacheExpireSeconds(Integer cacheExpireSeconds) {
        this.cacheExpireSeconds = cacheExpireSeconds;
    }
}
