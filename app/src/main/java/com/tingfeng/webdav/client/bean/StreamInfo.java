package com.tingfeng.webdav.client.bean;

import java.io.InputStream;

import okhttp3.Response;

public class StreamInfo {
    private Response response;
    private InputStream inputStream;
    /**
     * 此次流输出的文件大小,0表示为不限制流
     */
    private long contentLength;
    /**
     * 目标文件的总体大小
     */
    private long totalLength;
    private String filePathOrName;

    private Integer statusCode;

    public InputStream getInputStream() {
        return inputStream;
    }

    public void setInputStream(InputStream inputStream) {
        this.inputStream = inputStream;
    }

    public long getContentLength() {
        return contentLength;
    }

    public void setContentLength(long contentLength) {
        this.contentLength = contentLength;
    }

    public long getTotalLength() {
        return totalLength;
    }

    public void setTotalLength(long totalLength) {
        this.totalLength = totalLength;
    }

    public String getFilePathOrName() {
        return filePathOrName;
    }

    public void setFilePathOrName(String filePathOrName) {
        this.filePathOrName = filePathOrName;
    }

    public Integer getStatusCode() {
        return statusCode;
    }

    public void setStatusCode(Integer statusCode) {
        this.statusCode = statusCode;
    }

    public Response getResponse() {
        return response;
    }

    public void setResponse(Response response) {
        this.response = response;
    }
}
