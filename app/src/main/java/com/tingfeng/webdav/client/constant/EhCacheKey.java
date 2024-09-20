package com.tingfeng.webdav.client.constant;

/**
 * 默认存储的key-value都是String;
 * 默认会过期
 */
public enum EhCacheKey {
    /**
     * path_to_infos
     * 存储父相对 root 的路径 -> 子文件信息
     */
    PATH_TO_INFOS,
    /**
     * 存储相对root路径 -> 父目录路径
     */
    /*PATH_TO_PARENT_PATH*/;
}
