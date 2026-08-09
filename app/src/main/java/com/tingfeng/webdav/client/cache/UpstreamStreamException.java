package com.tingfeng.webdav.client.cache;

import java.io.IOException;

/**
 * 上游 WebDAV 流读取异常。
 * <p>
 * 包装上游网络读失败（连接中断/超时），用于区分「上游失败」与「客户端主动断开」：
 * HttpServer.isClientDisconnect() 前置排除本异常 → 上游失败返回 500 快速失败，
 * 而非误判为播放器正常断开（原行为导致播放器等待约 39s 后才感知失败）。
 */
public class UpstreamStreamException extends IOException {

    public UpstreamStreamException(String message, Throwable cause) {
        super(message, cause);
    }
}
