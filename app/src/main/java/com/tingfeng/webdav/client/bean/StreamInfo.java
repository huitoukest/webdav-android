package com.tingfeng.webdav.client.bean;

import lombok.Data;

import java.io.InputStream;

@Data
public class StreamInfo {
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
}
