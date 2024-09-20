package com.tingfeng.webdav.client.bean;

import cn.hutool.core.io.unit.DataSize;
import cn.hutool.core.io.unit.DataUnit;
import com.tingfeng.util.java.base.common.utils.datetime.DateUtils;
import lombok.Data;

import java.util.Date;
import java.util.Optional;

@Data
public class RemoteFileInfo {
    private int indexInParent;
    private Date created;
    /**
     * 是否是文件夹
     */
    private boolean dir;
    /**
     * 相对于 rootPath 的路径
     */
    private String relativePath;
    /**
     * 文件大小
     */
    private long contentLength;
    /**
     * 文件名称
     */
    private String name;

    /**
     * 文件展示名称
     */
    private String displayName;

    /**
     * 缓存的时间,刷新缓存时:
     * 1. 如果是文件夹则刷新其下所有文件缓存
     * 2. 如果自身是文件则刷新自身信息
     */
    private Date fileCacheTime;
    /**
     * 文件状态
     */
    private int statusCode;


    public String getDescribe(){
        String describe = String.format("【%s】【%s】 %s 创建时间:%s", this.indexInParent, this.dir ? "文件夹" : "文件", this.dir ? this.relativePath : this.getDisplayName(), DateUtils.getDateString(this.created));
        if(!this.dir){
            Long contentLength = Optional.ofNullable(this.contentLength).orElse(-1L);
            describe = describe + "\t 大小（MB）:" + DataSize.of(contentLength, DataUnit.BYTES).toMegabytes();
        }
        return describe;
    }


}
