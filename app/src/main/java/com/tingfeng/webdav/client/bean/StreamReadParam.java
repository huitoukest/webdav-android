package com.tingfeng.webdav.client.bean;

import lombok.Data;

@Data
public class StreamReadParam {
    private Long start;
    /**
     * null 则表示不限制
     */
    private Long end;
}
