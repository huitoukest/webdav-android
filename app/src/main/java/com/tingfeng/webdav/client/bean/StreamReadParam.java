package com.tingfeng.webdav.client.bean;

public class StreamReadParam {
    private Long start;
    /**
     * null 则表示不限制
     */
    private Long end;

    public Long getStart() {
        return start;
    }

    public void setStart(Long start) {
        this.start = start;
    }

    public Long getEnd() {
        return end;
    }

    public void setEnd(Long end) {
        this.end = end;
    }
}
