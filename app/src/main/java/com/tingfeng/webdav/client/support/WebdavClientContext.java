package com.tingfeng.webdav.client.support;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.net.URLEncodeUtil;
import cn.hutool.core.util.StrUtil;
import com.github.sardine.DavResource;
import com.github.sardine.Sardine;
import com.github.sardine.SardineFactory;
import com.github.sardine.impl.SardineImpl;
import com.github.sardine.impl.io.ContentLengthInputStream;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.cache.FileCache;
import com.tingfeng.webdav.client.constant.WebdavConstant;
import com.tingfeng.webdav.client.converter.RemoteFileInfoConverter;
import com.tingfeng.webdav.client.uil.HttpServer;
import lombok.Data;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.NTCredentials;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.AuthSchemes;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.ssl.SSLContextBuilder;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.rmi.RemoteException;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;


public class WebdavClientContext {
    private String baseUrl;
    private String rootPath ;
    private String currentPath;
    private Sardine sardine;
    private boolean isFile = false;
    private boolean tvMode = false;
    private static WebdavConfig globleWebdavConfig;
    private Map<Integer,RemoteFileInfo> indexToResMap ;
    private FileCache fileCache;

    public static void setWebdavConfig(WebdavConfig webdavConfig){
        globleWebdavConfig = webdavConfig;
    }

    public WebdavClientContext(){
        fileCache = new FileCache(WebdavConstant.CACHE_PATH,globleWebdavConfig.getCacheExpireSeconds() * 1000L);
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
    private CredentialsProvider createDefaultCredentialsProvider(String username, String password, String domain, String workstation)
    {
        CredentialsProvider provider = new BasicCredentialsProvider();
        if (username != null)
        {
            provider.setCredentials(
                    new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.NTLM),
                    new NTCredentials(username, password, workstation, domain));
            provider.setCredentials(
                    new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.BASIC),
                    new UsernamePasswordCredentials(username, password));
            provider.setCredentials(
                    new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.DIGEST),
                    new UsernamePasswordCredentials(username, password));
            provider.setCredentials(
                    new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.SPNEGO),
                    new NTCredentials(username, password, workstation, domain));
            provider.setCredentials(
                    new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.KERBEROS),
                    new UsernamePasswordCredentials(username, password));
        }
        return provider;
    }
    private Sardine getSardine() throws IOException {
        if(this.sardine == null){
            synchronized (WebdavClientContext.this) {
                if(this.sardine == null) {
                    try {
                        SSLContext sslContext = new SSLContextBuilder().loadTrustMaterial(null, (x509Certificates, s) -> true).build();
                    /*SSLConnectionSocketFactory sslConnectionSocketFactory = new SSLConnectionSocketFactory(sslContext, NoopHostnameVerifier.INSTANCE);
                    CloseableHttpClient httpClient = HttpClients.custom()
                            .setSSLSocketFactory(sslConnectionSocketFactory)
                            .build();*/
                        HttpClientBuilder httpClientBuilder = HttpClientBuilder
                                .create()
                                .setSSLContext(sslContext)
                                .setDefaultCredentialsProvider(createDefaultCredentialsProvider(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword(), null, null));
                        //this.sardine = SardineFactory.begin(globleWebdavConfig.getUserName(), globleWebdavConfig.getPassword());
                        //手动实现不校验https证书的逻辑
                        this.sardine = new SardineImpl(httpClientBuilder);
                        String url = toStanderUrl(this.rootPath + this.currentPath);
                        String encodeUrl = URLEncodeUtil.encode(url, StandardCharsets.UTF_8);
                        List<DavResource> davResources = this.getSardine().list(encodeUrl);
                        if (davResources != null) {
                            System.out.println("login success!");
                        }
                    }catch (NoSuchAlgorithmException | KeyStoreException | KeyManagementException e){
                        throw new RuntimeException(e);
                    }
                }
            }
        }
        return this.sardine;
    }

    public List<RemoteFileInfo> list() throws IOException {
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
    public void cleanCache(String relativePath){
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

    public void setCurrentPath(String relativePath,boolean isDir) {
        if(currentPath.equals(relativePath) || !isDir){
            this.currentPath = getParentPath(relativePath);
        }else {
            currentPath = relativePath;
        }
    }

    public void setCurrentPathByContext(Integer index) {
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

        InputStream inputStream = this.getSardine().get(encodeUrl, headers);
        StreamInfo streamInfo = new StreamInfo();
        streamInfo.setInputStream(inputStream);
        if(inputStream instanceof ContentLengthInputStream){
            streamInfo.setContentLength(((ContentLengthInputStream) inputStream).getLength());
        }else if(start != null && end != null) {
            streamInfo.setContentLength(end - start + 1);
        }else {
            streamInfo.setContentLength(0);
        }
        return streamInfo;
    }

    public void startServer(int index) throws IOException {
        RemoteFileInfo remoteFileInfo = indexToResMap.get(index);
        HttpServer.startServer(streamReadParam -> {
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
        },remoteFileInfo.getDisplayName(),event -> this.setTvMode(false));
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
