package com.tingfeng.webdav.client.support;


import com.thegrizzlylabs.sardineandroid.DavResource;
import com.thegrizzlylabs.sardineandroid.Sardine;
import com.thegrizzlylabs.sardineandroid.impl.OkHttpSardine;
import com.thegrizzlylabs.sardineandroid.util.SardineUtil;
import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.cache.FileCache;
import com.tingfeng.webdav.client.converter.RemoteFileInfoConverter;
import com.tingfeng.webdav.client.uil.HttpServer;
import com.tingfeng.webdav.client.uil.OKHttpUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.net.URLEncodeUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.server.SimpleServer;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;


public class WebdavClientContext {
    private String baseUrl;
    private String rootPath ;
    private String currentPath;
    private boolean isFile = false;
    private boolean tvMode = false;
    private static WebdavConfig globleWebdavConfig;
    private Map<Integer,RemoteFileInfo> indexToResMap ;
    private FileCache fileCache;
    private static Sardine sardine;

    public WebdavClientContext(WebdavConfig webdavConfig,String dir){
        globleWebdavConfig = webdavConfig;
        fileCache = new FileCache(dir,globleWebdavConfig.getCacheExpireSeconds() * 1000L);
        this.indexToResMap = new HashMap<>();
        this.baseUrl = globleWebdavConfig.getBaseUrl();
        this.rootPath = this.getParentPath(this.baseUrl) + "/";
        String[] pathArray = baseUrl.split("/");
        if(pathArray.length > 1){
            this.currentPath = "/" + pathArray[pathArray.length - 1];
        }else {
            this.currentPath = "/";
        }
    }

    private Sardine getSardine() throws IOException {
        if(this.sardine == null){
            synchronized (WebdavClientContext.this) {
                if(this.sardine == null) {
                    /*SSLConnectionSocketFactory sslConnectionSocketFactory = new SSLConnectionSocketFactory(sslContext, NoopHostnameVerifier.INSTANCE);
                    CloseableHttpClient httpClient = HttpClients.custom()
                            .setSSLSocketFactory(sslConnectionSocketFactory)
                            .build();*/
                    //httpClientBuilder.setDefaultCredentialsProvider(createDefaultCredentialsProvider(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), null, null));
                    sardine = new OkHttpSardine();
                    sardine.setCredentials(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), true);
                    //this.sardine = SardineFactory.begin(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword());
                    //手动实现不校验https证书的逻辑
                    //this.sardine = new SardineImpl(httpClientBuilder);
                    String url = toStanderUrl(this.rootPath + this.currentPath);
                    String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
                    List<DavResource> davResources = this.getSardine().list(encodeUrl);
                    if (davResources != null) {
                        System.out.println("login success!");
                    }
                }
            }
        }
        return this.sardine;
    }

    public synchronized List<RemoteFileInfo> list() throws IOException {
        Date date = new Date();
        List<RemoteFileInfo> list = fileCache.getList(this.currentPath,RemoteFileInfo.class);
        if(null == list){
            list = new ArrayList<>();
            String url = toStanderUrl(this.rootPath + this.currentPath);
            String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
            List<DavResource> davResources = this.getSardine().list(encodeUrl);
            for (int i = 0; i < davResources.size(); i++) {
                RemoteFileInfo remoteFileInfo = RemoteFileInfoConverter.from(davResources.get(i));
                remoteFileInfo.setIndexInParent(i);
                remoteFileInfo.setFileCacheTime(date);
                list.add(remoteFileInfo);
            }
            fileCache.put(this.currentPath, list);
        }
        indexToResMap.clear();
        for (int i = 0; i < list.size(); i++) {
            indexToResMap.put(i, list.get(i));
        }
        if(CollectionUtil.isEmpty(list)){
             this.currentPath = getParentPath(this.currentPath);
             if(!baseUrl.endsWith(this.currentPath)) {
                 return list();
             }
        }
        return list;
    }

    /**
     * 仅文件夹刷新生效
     * @param relativePath
     */
    public synchronized void cleanCache(String relativePath){
        List<RemoteFileInfo> list = fileCache.getList(relativePath,RemoteFileInfo.class);
        if(CollectionUtil.isNotEmpty(list)){
            List<String> keys = list.stream().map(RemoteFileInfo::getRelativePath).collect(Collectors.toList());
            this.fileCache.remove(keys);
        }
    }

    public boolean isAvailableIndex(Integer index){
        return indexToResMap.get(index) != null;
    }


    public boolean isFile(Integer index) {
        RemoteFileInfo davResource = indexToResMap.get(index);
        return !davResource.isDir();
    }

    public synchronized void setCurrentPath(String relativePath,boolean isDir) {
        if(currentPath.equals(relativePath) || !isDir){
            this.currentPath = getParentPath(relativePath);
        }else {
            currentPath = relativePath;
        }
    }

    public synchronized void setCurrentPathByContext(Integer index) {
        RemoteFileInfo remoteFileInfo = indexToResMap.get(index);
        if(remoteFileInfo == null){
            return;
        }
        String targetPath = remoteFileInfo.getRelativePath();
        if(currentPath.equals(targetPath) || !remoteFileInfo.isDir()){
            //Cache<String, String> pathToParent = EhcacheUtil.getCache(EhCacheKey.PATH_TO_PARENT_PATH);
            this.currentPath = getParentPath(targetPath);
        }else {
            currentPath = targetPath;
        }
    }

    public String getParentPath(String path){
        String[] pathArray = path.split("/");
        if(pathArray.length > 1){
            pathArray[pathArray.length - 1] = null;
        }
        String parentPath = Arrays.asList(pathArray).stream().filter(Objects::nonNull).collect(Collectors.joining("/"));
        if(StrUtil.isEmpty(parentPath)){
            return currentPath;
        }
        return parentPath;
    }

    public StreamInfo read(String url, Long start, Long end) throws IOException {
        String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
        Map<String,String> headers = new HashMap<>();
        String range = String.format("bytes=%s-%s", start,end);
        if(end == null){
            range = String.format("bytes=%s-", start);
        }
        headers.put("range",range);
        if(start == null){
            headers.remove("range");
        }
        /*RemoteFileInfo remoteFileInfo = indexToResMap.values()
                .stream().filter(it -> url.endsWith(it.getRelativePath()))
                .findFirst().orElse(null);*/
        StreamInfo streamInfo = new StreamInfo();
        Response response = OKHttpUtil.getResponse(encodeUrl, globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), headers);
        streamInfo.setResponse(response);

        ResponseBody body = response.body();
        InputStream inputStream = body.byteStream();
        streamInfo.setInputStream(inputStream);
        if(null != response){
            streamInfo.setContentLength(body.contentLength());
        }else if(start != null && end != null) {
            streamInfo.setContentLength(end - start + 1);
        }else {
            streamInfo.setContentLength(0);
        }
        return streamInfo;
    }

    public HttpServerInfo<SimpleServer> startServer(String ip,String relativePath) throws IOException {
        RemoteFileInfo remoteFileInfo = indexToResMap.values()
                .stream().filter(it -> it.getRelativePath().equals(relativePath))
                .findFirst().orElse(null);
        return HttpServer.startServer(ip,streamReadParam -> {
            try {
                String url = this.rootPath + remoteFileInfo.getRelativePath();
                url = toStanderUrl(url);
                StreamInfo streamInfo = read(url, streamReadParam.getStart(), streamReadParam.getEnd());
                streamInfo.setTotalLength(remoteFileInfo.getContentLength());
                streamInfo.setFilePathOrName(remoteFileInfo.getDisplayName());
                streamInfo.setStatusCode(remoteFileInfo.getStatusCode());
                return streamInfo;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        },remoteFileInfo.getDisplayName());
    }

    public static String toStanderUrl(String url){
        return url.replaceAll("//","/").replace(":/","://");
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getRootPath() {
        return rootPath;
    }

    public void setRootPath(String rootPath) {
        this.rootPath = rootPath;
    }

    public String getCurrentPath() {
        return currentPath;
    }

    public void setCurrentPath(String currentPath) {
        this.currentPath = currentPath;
    }

    public void setSardine(Sardine sardine) {
        this.sardine = sardine;
    }

    public boolean isFile() {
        return isFile;
    }

    public void setFile(boolean file) {
        isFile = file;
    }

    public boolean isTvMode() {
        return tvMode;
    }

    public void setTvMode(boolean tvMode) {
        this.tvMode = tvMode;
    }

    public static WebdavConfig getGlobleWebdavConfig() {
        return globleWebdavConfig;
    }

    public static void setGlobleWebdavConfig(WebdavConfig globleWebdavConfig) {
        WebdavClientContext.globleWebdavConfig = globleWebdavConfig;
    }

    public Map<Integer, RemoteFileInfo> getIndexToResMap() {
        return indexToResMap;
    }

    public void setIndexToResMap(Map<Integer, RemoteFileInfo> indexToResMap) {
        this.indexToResMap = indexToResMap;
    }

    public FileCache getFileCache() {
        return fileCache;
    }

    public void setFileCache(FileCache fileCache) {
        this.fileCache = fileCache;
    }
}
