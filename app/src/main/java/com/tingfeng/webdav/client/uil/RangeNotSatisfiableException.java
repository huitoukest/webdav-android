package com.tingfeng.webdav.client.uil;

import java.io.IOException;

/**
 * 服务器返回 416 Range Not Satisfiable 时抛出的异常
 */
public class RangeNotSatisfiableException extends IOException {
    public RangeNotSatisfiableException() {
        super("Range not satisfiable");
    }
}
