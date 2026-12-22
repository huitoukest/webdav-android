package com.tingfeng.webdav.client.converter;

import com.thegrizzlylabs.sardineandroid.DavResource;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.uil.ContentTypeUtil;

public class RemoteFileInfoConverter {
    public static RemoteFileInfo from(DavResource davResource){
        RemoteFileInfo info = new RemoteFileInfo();
        info.setRelativePath(davResource.getPath());
        info.setContentLength(davResource.getContentLength());
        info.setName(davResource.getName());
        info.setDisplayName(davResource.getDisplayName());
        info.setStatusCode(davResource.getStatusCode());
        info.setCreated(davResource.getCreation());
        info.setModified(davResource.getModified());
        info.setEtag(davResource.getEtag());
        info.setDir(davResource.isDirectory() || ContentTypeUtil.isDirectory(davResource.getContentType()));
        return info;
    }
}
