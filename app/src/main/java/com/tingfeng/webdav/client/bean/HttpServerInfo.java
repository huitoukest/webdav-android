package com.tingfeng.webdav.client.bean;

public class HttpServerInfo <T>{
    private T server;
    private String url;

    public T getServer() {
        return server;
    }

    public void setServer(T server) {
        this.server = server;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }
}
