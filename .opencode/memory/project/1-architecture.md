[CONTRADICTION: 接手旧项目 → 优先 2-code-style.md + 3-reference.md]

# 项目架构

## 项目定位于拓扑

**听风云盘** — 单模块 Android 应用，WebDAV 客户端 + DLNA 投屏 + 本地播放。

```
┌─────────────────────────────────────────────────┐
│  Android Application (com.tingfeng.webdav)      │
│  ┌───────────────────────────────────────────┐  │
│  │  WebView UI (assets/page/)                │  │
│  │  Zepto.js + FrozenUI CSS                  │  │
│  │  index.html → 登录配置                     │  │
│  │  content.html → 文件浏览/播放/投屏           │  │
│  └──────────────┬────────────────────────────┘  │
│                 │ @JavascriptInterface           │
│  ┌──────────────▼────────────────────────────┐  │
│  │  Controller Layer                         │  │
│  │  MainActivity · ContentController         │  │
│  │  VideoPlayerActivity                      │  │
│  └──────────────┬────────────────────────────┘  │
│  ┌──────────────▼────────────────────────────┐  │
│  │  Support / Context Layer                  │  │
│  │  WebdavClientContext (WebDAV 操作核心)      │  │
│  │  MyAndroidUpnpServiceImpl (DLNA Service)  │  │
│  │  HttpServer (嵌入式 Jetty 流媒体服务器)      │  │
│  └──────────────┬────────────────────────────┘  │
│  ┌──────────────▼────────────────────────────┐  │
│  │  Cache Layer                              │  │
│  │  FileCache (JSON 持久化缓存)               │  │
│  │  StreamCacheProxy (流式缓存代理)            │  │
│  └───────────────────────────────────────────┘  │
└─────────────────────────────────────────────────┘
```

## 物理包层级

```
com.tingfeng.webdav.client
├── bean/          POJO/DTO（5 个类）
├── cache/         缓存层（2 个类）
├── constant/      常量/枚举（3 个文件）
├── controller/    Activity + 控制器（3 个类）
├── converter/     对象转换（1 个类）
├── support/       基础设施服务（8 个类）
└── uil/           工具类（11 个类）
```

## 模块职责表

| 包 | 职责 | 关键类 |
|----|------|--------|
| `controller` | 界面层，WebView JS Bridge | MainActivity, ContentController, VideoPlayerActivity |
| `bean` | 数据传输对象 | WebdavConfig, RemoteFileInfo, StreamInfo, HttpServerInfo, StreamReadParam |
| `support` | 业务逻辑/基础设施 | WebdavClientContext(WebDAV核心), MyAndroidUpnpServiceImpl(DLNA Service), AsyncTaskExecutor, HttpAsyncTask, DLNASAXParser, UDPBroadcast, UDPMulticast |
| `uil` | 工具类 | HttpServer(嵌入Jetty), OKHttpUtil, ConfigUtil(AES加密), DLNAUtil, PlayerLauncher, IpUtil, JsUtil, MimeType, AppUtil(线程池), PermissionUtil, ContentTypeUtil |
| `cache` | 文件缓存 | FileCache(JSON持久化), StreamCacheProxy(流缓存) |
| `constant` | 常量/枚举 | CloudProvider, WebdavConstant, EhCacheKey |
| `converter` | 转换器 | RemoteFileInfoConverter |

## 技术框架表

| 类别 | 技术 | 版本 |
|------|------|------|
| 语言 | Java | 8 (1.8) |
| 构建 | Gradle + Android Gradle Plugin | 8.7 / 8.5.2 |
| Android SDK | compileSdk / minSdk / targetSdk | 36 / 24 / 36 |
| UI 框架 | WebView + Zepto.js + FrozenUI CSS 2.0.0 | — |
| WebDAV | Sardine-Android (OkHttp) | 0.8 |
| 视频播放 | libVLC Android | 3.6.0 |
| DLNA/UPnP | Cling | 2.1.2 |
| 嵌入式 HTTP | Jetty (8.1.22, 本地 JAR) | 8.1.22.v20160922 |
| Servlet API | javax.servlet-api (本地 JAR) | 3.1.0 |
| JSON | FastJSON | 1.2.52 |
| 工具库 | Hutool | 5.8.20 |
| 工具库 | tingfengutil-java-base | 0.2.5 |
| UI 组件 | AndroidX AppCompat + Material + Navigation | 1.3.0 / 1.4.0 / 2.3.5 |

## 技术选型要点（代码推理）

- **WebView 作为 UI 层**：整个应用界面由 HTML/JS 渲染，Java 层通过 `@JavascriptInterface` 暴露 API
- **嵌入式 Jetty 用于本地流媒体代理**：启动 8888 端口，将远程 WebDAV 文件流通过 Range 分片代理到本地网络，供 VLC/DLNA 使用
- **AES 加密存储配置**：WebDAV 账号密码通过 AES 加密写入 `config.properties`
- **自实现缓存**：FileCache 用 JSON 文件 + hash 分桶实现持久化 KV 缓存；StreamCacheProxy 实现分块流缓存，支持 LRU 淘汰和 MD5 校验
