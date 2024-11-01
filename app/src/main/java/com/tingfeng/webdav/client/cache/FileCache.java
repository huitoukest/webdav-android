package com.tingfeng.webdav.client.cache;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.nio.charset.Charset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.thread.ThreadUtil;

/**
 * 一个简单的文件持久化缓存工具； 过期清理每10s检查一次
 * 默认kv均使用自动使用json序列号
 * 1. 增加缓存功能
 * 2. 清理过期缓存功能
 * 3. 文件过期相关数据保存至缓存同级别目录下,名称 = md5(path)
 * bug: 从不过期调整为过期时,部分缓存文件清理不掉
 */
public class FileCache {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Integer HASH_KEY_MAX_VALUE = 1000;
    private String dataPath;
    private Map<Object,Object> map = new HashMap();
    /**
     * 不同缓存路径到过期时间的Map
     */
    private static final Map<String,Long> PATH_TO_EXPIRE_MILLS_MAP = new HashMap();
    static {
        new Thread(() -> {
            try{
                while (true){
                    PATH_TO_EXPIRE_MILLS_MAP.forEach((rootPath,expireMills) -> {
                        removeExpireItem(rootPath, expireMills);
                    });
                    ThreadUtil.sleep(10000);
                }
            }catch (Exception e){
                System.out.println("file expire task run error:" + e.getMessage());
                e.printStackTrace();
                System.exit(1);
            }
        }).start();
    }

    public static void removeExpireItem(String rootPath,long expireMills){
        String expireFilePath = getCacheExpireFilePath(rootPath);
        JSONObject fileJSONObj = getFileJSONObj(expireFilePath);
        List<String> expireKeys = fileJSONObj.entrySet()
                .stream()
                .filter(entry -> System.currentTimeMillis() - ((Long) entry.getValue()) > expireMills)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
        new FileCache(rootPath).remove(expireKeys);
        expireKeys.forEach(fileJSONObj::remove);
        FileUtil.writeBytes(fileJSONObj.toJSONString().getBytes(UTF8), expireFilePath);
    }

    /**
     * 合并文件的过期数据
     * @param keyToCacheTimeMap
     */
    private void mergeExpireFile(Map<String,Long> keyToCacheTimeMap){
        String expireFilePath = getCacheExpireFilePath(this.dataPath);
        JSONObject fileJSONObj = getFileJSONObj(expireFilePath);
        fileJSONObj.putAll(keyToCacheTimeMap);
        FileUtil.writeBytes(fileJSONObj.toJSONString().getBytes(UTF8), expireFilePath);
    }


    /**
     * 数据保存的目录
     * @param dataPath
     */
    public FileCache(String dataPath){
        this.dataPath = dataPath;
        if(!FileUtil.exist(dataPath)){
            FileUtil.mkdir(dataPath);
        }
    }
    /**
     * 数据保存的目录
     * @param dataPath
     */
    public FileCache(String dataPath,long expireMills){
        this(dataPath);
        if(expireMills > 0) {
            PATH_TO_EXPIRE_MILLS_MAP.put(dataPath, expireMills);
        }
    }

    /**
     * 清空所有缓存数据
     */
    public void clean(){
        FileUtil.clean(dataPath);
        map.clear();
    }

    /**
     * @param keys
     * @param <K>
     */
    public <K> void remove(Collection<K> keys){
        if( CollectionUtil.isEmpty(keys)){
            return;
        }
        Map<Object, List<Object>> hashKeyMap = keys.stream()
                .map(it -> new Object[]{this.getHashKey(it), toJSONStr(it)})
                .collect(Collectors.groupingBy(arr -> arr[0],Collectors.mapping(arr -> arr[1],Collectors.toList())));
        hashKeyMap.forEach((hashKey,keyList) -> {
            Object firstKey = keyList.get(0);
            String filePath = this.dataPath + "/" + hashKey;
            JSONObject fileJSONObj = getFileJSONObj(firstKey);
            if(!fileJSONObj.isEmpty()) {
                keyList.forEach(key -> {
                    fileJSONObj.remove(key);
                    map.remove(key);
                });
                if(fileJSONObj.isEmpty()){
                    FileUtil.del(filePath);
                }else {
                    FileUtil.writeBytes(fileJSONObj.toJSONString().getBytes(UTF8), filePath);
                }
            }else {
                FileUtil.del(filePath);
            }
        });
    }

    public <K,V> void put(K k,V v){
        if(k == null){
            throw new RuntimeException("k不能为空!");
        }
        map.put(k,v);
        JSONObject fileJSONObj = getFileJSONObj(k);
        fileJSONObj.put(toJSONStr(k),v);
        FileUtil.writeBytes(fileJSONObj.toJSONString().getBytes(UTF8),getFilePath(k));

        Map<String,Long> expireMap = new HashMap<>();
        expireMap.put(toJSONStr(k),System.currentTimeMillis());
        mergeExpireFile(expireMap);
    }

    private static  <K,V> JSONObject getFileJSONObj(String filePath){
        if (FileUtil.exist(filePath)) {
            byte[] bytes = FileUtil.readBytes(filePath);
            String string = new String(bytes, Charset.forName("UTF-8"));
            JSONObject jsonObject = JSON.parseObject(string);
            return jsonObject;
        }
        return new JSONObject();
    }

    private static  <K,V> JSONObject getFileJSONObj(String rootPath,K k){
        String filePath = getFilePath(rootPath, k);
        return getFileJSONObj(filePath);
    }

    private  <K,V> JSONObject getFileJSONObj(K k){
        return getFileJSONObj(this.dataPath, k);
    }

    public <K,V> V get(K k,Class<V> v){
        Object object = map.get(k);
        if(object == null){
            String filePath = getFilePath(this.dataPath,k);
            if (FileUtil.exist(filePath)) {
                byte[] bytes = FileUtil.readBytes(filePath);
                String string = new String(bytes, UTF8);
                JSONObject jsonObject = JSON.parseObject(string);
                Object targetObj = jsonObject.get(toJSONStr(k));
                if(null != targetObj){
                    if(targetObj instanceof JSONObject) {
                        object = ((JSONObject) targetObj).toJavaObject(v);
                    }else {
                        object = targetObj;
                    }
                    map.put(k, object);
                }
            }
        }
        return (V) object;
    }

    public <K,V> List<V> getList(K k, Class<V> v){
        Object object = map.get(k);
        if(object == null){
            String filePath = getFilePath(this.dataPath,k);
            if (FileUtil.exist(filePath)) {
                byte[] bytes = FileUtil.readBytes(filePath);
                String string = new String(bytes, Charset.forName("UTF-8"));
                JSONObject jsonObject = JSON.parseObject(string);
                JSONArray jsonArray = jsonObject.getJSONArray(toJSONStr(k));
                if(null != jsonArray){
                    object = jsonArray.toJavaList(v);
                    map.put(k, object);
                }
            }
        }
        return (List<V>) object;
    }

    private  static <K> String getFilePath(String rootPath,K k){
        return rootPath + "/"  + getHashKey(k);
    }

    private  <K> String getFilePath(K k){
        return this.dataPath + "/"  + getHashKey(k);
    }

    /**
     * 多个k生成的HashKey值是相同的, 实际查找时需要通过等值匹配查找
     * 所以hashKey对应的文件中是一个 Map对象的二次映射,如此来防止文件过多的情况
     * @param k
     * @return
     * @param <K>
     */
    private static  <K> String getHashKey(K k){
        return getEncodeHashKey(k);
    }

    private static <K> String getEncodeHashKey(K k) {
        if(k == null){
            throw new RuntimeException("k不能为空");
        }
        String jsonString = toJSONStr(k);
        String string = encodeToHashKey(jsonString, HASH_KEY_MAX_VALUE).toString();
        return string;
    }

    private static Integer encodeToHashKey(String str,int maxValue){
        int sum = str.length();
        byte[] bytes = str.getBytes();
        for (int i = 0; i < bytes.length; i++) {
            sum += bytes[i];
            if(sum > maxValue){
                sum = sum % maxValue;
            }
        }
        return sum;
    }

    private static String getCacheExpireFilePath(String path){
        String expireFilePath = path + "/" + getHashKey(path) + "_expire";
        return expireFilePath;
    }

    private static String toJSONStr(Object o){
        if(o instanceof CharSequence){
            return o.toString();
        }
        return JSON.toJSONString(o);
    }
}
