package com.tingfeng.webdav.client.bean;

import com.alibaba.fastjson.annotation.JSONField;
import com.tingfeng.util.java.base.common.utils.datetime.DateFormat;
import com.tingfeng.util.java.base.common.utils.datetime.DateUtils;

import java.util.Date;
import java.util.Optional;

import cn.hutool.core.io.unit.DataSize;
import cn.hutool.core.io.unit.DataUnit;

public class RemoteFileInfo {
    private int indexInParent;

    @JSONField(format = DateFormat.FORMAT_YYYYMMDDHHMMSS_CHN)
    private Date created;
    /** 远端最后修改时间（缓存版本标识用，部分 WebDAV 服务不返回） */
    @JSONField(format = DateFormat.FORMAT_YYYYMMDDHHMMSS_CHN)
    private Date modified;
    /** 远端 ETag（缓存版本标识用，部分 WebDAV 服务不返回） */
    private String etag;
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
    @JSONField(format = DateFormat.FORMAT_YYYYMMDDHHMMSS_CHN)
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

    public int getIndexInParent() {
        return indexInParent;
    }

    public void setIndexInParent(int indexInParent) {
        this.indexInParent = indexInParent;
    }

    public Date getCreated() {
        return created;
    }

    public void setCreated(Date created) {
        this.created = created;
    }

    public Date getModified() {
        return modified;
    }

    public void setModified(Date modified) {
        this.modified = modified;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public boolean isDir() {
        return dir;
    }

    public void setDir(boolean dir) {
        this.dir = dir;
    }

    public String getRelativePath() {
        return relativePath;
    }

    public void setRelativePath(String relativePath) {
        this.relativePath = relativePath;
    }

    public long getContentLength() {
        return contentLength;
    }

    public void setContentLength(long contentLength) {
        this.contentLength = contentLength;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public Date getFileCacheTime() {
        return fileCacheTime;
    }

    public void setFileCacheTime(Date fileCacheTime) {
        this.fileCacheTime = fileCacheTime;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public void setStatusCode(int statusCode) {
        this.statusCode = statusCode;
    }
}
