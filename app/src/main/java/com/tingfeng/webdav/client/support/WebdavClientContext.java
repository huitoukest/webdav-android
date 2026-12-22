package com.tingfeng.webdav.client.support;


import android.util.Log;

import com.alibaba.fastjson.JSON;
import com.thegrizzlylabs.sardineandroid.DavResource;
import com.thegrizzlylabs.sardineandroid.Sardine;
import com.thegrizzlylabs.sardineandroid.impl.OkHttpSardine;
import com.tingfeng.webdav.client.bean.HttpServerInfo;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.cache.BlockCacheStreamSource;
import com.tingfeng.webdav.client.cache.FileCache;
import com.tingfeng.webdav.client.cache.StreamSource;
import com.tingfeng.webdav.client.converter.RemoteFileInfoConverter;
import com.tingfeng.webdav.client.uil.HttpServer;
import com.tingfeng.webdav.client.uil.OKHttpUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.net.URLEncodeUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.http.server.SimpleServer;
import okhttp3.Response;
import okhttp3.ResponseBody;


public class WebdavClientContext {
    private static final String TAG = "WebdavClientContext";
    private String baseUrl;
    private String rootPath ;
    private String currentPath;
    private String cacheDir;
    private boolean isFile = false;
    private boolean tvMode = false;
    private static WebdavConfig globleWebdavConfig;
    private Map<Integer,RemoteFileInfo> indexToResMap ;
    private FileCache fileCache;
    private static Sardine sardine;
    /** 当前播放的流数据源（StreamSource）：startServer 保存引用，closeStreamProxy 关闭（close 链路入口） */
    private StreamSource currentCacheProxy;

    public WebdavClientContext(WebdavConfig webdavConfig,String dir){
        globleWebdavConfig = webdavConfig;
        this.baseUrl = globleWebdavConfig.getBaseUrl();
        this.cacheDir = dir;
        String cacheNs = SecureUtil.md5(baseUrl);
        String cacheDirPath = dir + "/cache_" + cacheNs;
        fileCache = new FileCache(cacheDirPath, globleWebdavConfig.getCacheExpireSeconds() * 1000L);
        this.indexToResMap = new HashMap<>();
        this.rootPath = this.getParentPath(this.baseUrl) + "/";
        String[] pathArray = baseUrl.split("/");
        if(pathArray.length > 1){
            this.currentPath = "/" + pathArray[pathArray.length - 1];
        }else {
            this.currentPath = "/";
        }
    }

    private static OkHttpClient createUnsafeOkHttpClient() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustAllCerts, new java.security.SecureRandom());
            return new OkHttpClient.Builder()
                .sslSocketFactory(sslContext.getSocketFactory(), (X509TrustManager) trustAllCerts[0])
                .hostnameVerifier((hostname, session) -> true)
                .build();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Sardine getSardine() throws IOException {
        if(this.sardine == null){
            synchronized (WebdavClientContext.this) {
                if(this.sardine == null) {
                    sardine = new OkHttpSardine(createUnsafeOkHttpClient());
                    sardine.setCredentials(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), true);
                }
            }
        }
        return this.sardine;
    }

    /**
     * 登录凭据校验：PROPFIND 请求验证账号密码
     * 不写缓存、不改路径、不递归，仅验证凭据有效性
     * 凭据错误时抛 SardineException(401/403)
     */
    public void verifyLogin() throws IOException {
        String url = toStanderUrl(this.rootPath + this.currentPath);
        String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
        this.getSardine().list(encodeUrl);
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
                remoteFileInfo.setFileCacheTime(date);
                list.add(remoteFileInfo);
            }
            // 统一按创建时间排序（早→晚，无时间排最后），服务端 PROPFIND 返回顺序不稳定
            sortByCreated(list);
            fileCache.put(this.currentPath, list);
        }
        indexToResMap.clear();
        for (int i = 0; i < list.size(); i++) {
            list.get(i).setIndexInParent(i);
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
     * 按创建时间排序（升序，null 排最后）
     * @param list
     */
    private void sortByCreated(List<RemoteFileInfo> list){
        list.sort(Comparator.comparing(RemoteFileInfo::getCreated,
                Comparator.nullsLast(Comparator.naturalOrder())));
    }

    /**
     * 仅文件夹刷新生效
     * @param relativePath
     */
    public synchronized void cleanCache(String relativePath){
        if(relativePath == null) return;
        List<RemoteFileInfo> list = fileCache.getList(relativePath,RemoteFileInfo.class);
        if(CollectionUtil.isNotEmpty(list)){
            List<String> keys = list.stream().map(RemoteFileInfo::getRelativePath).collect(Collectors.toList());
            this.fileCache.remove(keys);
        }
    }

    /**
     * 删除指定路径的目录列表缓存（key = path 本身）
     * refresh 时使用，确保下次 list() 重新从网络拉取
     * @param path 目录路径（与 list() 的 currentPath key 一致）
     */
    public synchronized void cleanListCache(String path){
        if(path == null) return;
        this.fileCache.remove(Collections.singletonList(path));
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

    public boolean isRootPath(){
        String[] pathArray = getCurrentPath().split("/");
        if(pathArray.length > 1){
            pathArray[pathArray.length - 1] = null;
        }
        String parentPath = Arrays.asList(pathArray).stream().filter(Objects::nonNull).collect(Collectors.joining("/"));
        if(StrUtil.isEmpty(parentPath)){
            return true;
        }
        return false;
    }

    public StreamInfo read(String url, Long start, Long end) throws IOException {
        String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
        Map<String,String> headers = new HashMap<>();
        String range = String.format("bytes=%s-%s", start,end);
        if(end == null){
            range = String.format("bytes=%s-", start);
        }
        headers.put("Range",range);
        if(start == null){
            headers.remove("Range");
        }
        headers.put("Connection","Keep-Alive");
        /*RemoteFileInfo remoteFileInfo = indexToResMap.values()
                .stream().filter(it -> url.endsWith(it.getRelativePath()))
                .findFirst().orElse(null);*/
        //Log.i("读取流参数:", JSON.toJSONString(headers));
        StreamInfo streamInfo = new StreamInfo();
        Response response = OKHttpUtil.getResponse(encodeUrl, globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), headers);
        //Log.i("响应参数:", JSON.toJSONString(response.headers()));
        streamInfo.setResponse(response);
        streamInfo.setStatusCode(response.code());
        ResponseBody body = response.body();
        InputStream inputStream = body.byteStream();
        streamInfo.setInputStream(inputStream);
        if(body != null){
            streamInfo.setContentLength(body.contentLength());
        }else if(start != null && end != null) {
            streamInfo.setContentLength(end - start + 1);
        }else {
            streamInfo.setContentLength(-1);
        }
        return streamInfo;
    }

    public HttpServerInfo<SimpleServer> startServer(String ip,String relativePath) throws IOException {
        RemoteFileInfo remoteFileInfo = indexToResMap.values()
                .stream().filter(it -> it.getRelativePath().equals(relativePath))
                .findFirst().orElse(null);
        if (remoteFileInfo == null) return null;
        // fileId 纳入远端版本（长度 + 创建/修改时间 + ETag），避免文件变更（含同大小覆盖）后复用陈旧缓存
        String fileId = SecureUtil.md5(relativePath + "|" + remoteFileInfo.getContentLength()
                + "|" + (remoteFileInfo.getCreated() != null ? remoteFileInfo.getCreated().getTime() : 0L)
                + "|" + (remoteFileInfo.getModified() != null ? remoteFileInfo.getModified().getTime() : 0L)
                + "|" + (remoteFileInfo.getEtag() != null ? remoteFileInfo.getEtag() : ""));
        String streamUrl = toStanderUrl(this.rootPath + remoteFileInfo.getRelativePath());
        // 切换播放：先关闭旧数据源（释放引用计数/注销活跃目录），
        // 避免新旧流同时操作同一缓存目录
        closeStreamProxy();
        // 组装门面：StreamSource 契约（缓存索引/限流/清理/网络段/落盘/续传全部内部化）
        BlockCacheStreamSource source = new BlockCacheStreamSource(cacheDir, fileId, streamUrl,
                globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword());
        currentCacheProxy = source;
        // 预探测文件总大小：HEAD→Range 两级探测提前完成，
        // 首次浏览器请求时 totalLength 已知（206 而非全量降级），解决首次播放报错
        long probeStart = System.currentTimeMillis();
        boolean probed = source.ensureTotalLength();
        Log.i("startServer", "预探测(HEAD→Range) totalLength=" + source.getTotalLength()
                + ", 耗时=" + (System.currentTimeMillis() - probeStart) + "ms"
                + (probed ? "" : " (失败,浏览器请求时将再次探测)"));
        return HttpServer.startCachedServer(ip, fileId, null, source, remoteFileInfo.getDisplayName());
    }

    /**
     * 关闭当前流数据源（close 链路：closePlay/cleanup → closeStreamProxy；
     * 保留旧方法名内部转发，ContentController 零改动）。
     * <p>
     * 幂等：currentCacheProxy 为 null 时直接返回；关闭后置空引用。
     * close() 内部释放 Cleaner 引用计数（最后一次释放时清理任务自动停止）+ 活跃目录注销。
     */
    public void closeStreamProxy() {
        if (currentCacheProxy != null) {
            try {
                currentCacheProxy.close();
            } catch (IOException e) {
                // StreamSource extends Closeable，close() 声明 IOException；此处内部消化
                // 保持方法签名不变（ContentController 零改动约束）
                Log.w(TAG, "关闭流数据源异常", e);
            }
            currentCacheProxy = null;
        }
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

    public String getPlayUrl(String relativePath) {
        String url = this.rootPath + relativePath;
        url = toStanderUrl(url);
        String[] split = url.split("://");
        url = String.format("%s://%s:%s@%s", split[0], globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), split[1]);
        String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
        return encodeUrl;
    }

    /**
     * 刷新索引，补偿 startServer 找不到文件的情况。
     * 当 indexToResMap 中不存在指定文件的条目时，清理父目录缓存并重新拉取列表以重建索引。
     * @param relativePath 文件相对路径
     */
    public synchronized void refreshIndex(String relativePath) {
        if(relativePath == null) return;
        String parentPath = getParentPath(relativePath);
        cleanCache(parentPath);
        String savedPath = this.currentPath;
        try {
            this.currentPath = parentPath;
            list(); // 重新拉取列表，重建 indexToResMap
        } catch (IOException e) {
            Log.e("WebdavClientContext", "refreshIndex error for: " + relativePath, e);
        } finally {
            this.currentPath = savedPath;
        }
    }
}
