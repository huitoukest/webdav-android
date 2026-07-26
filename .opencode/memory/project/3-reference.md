# 项目资料

## 命令手册

### 构建

```bash
# Windows
gradlew.bat assembleDebug          # 构建 Debug APK
gradlew.bat assembleRelease         # 构建 Release APK
gradlew.bat clean                   # 清理构建产物

# 指定 ABI 构建
gradlew.bat assembleDebug -Pabi=x86,x86_64,armeabi-v7a,armeabi
```

### 调试

- APK 输出：`app/build/outputs/apk/`
- ABI 拆分已启用，universal APK 也同时生成

## ⚠️ 已知陷阱

| 陷阱 | 说明 |
|------|------|
| 🧊 **compileSdk 36 警告** | AGP 8.5.2 未正式测试 compileSdk 36，已通过 `android.suppressUnsupportedCompileSdk=36` 抑制 |
| ☕ **JDK 21 弃用警告** | 项目编译目标 Java 8，JDK 21 下会有弃用警告，已通过属性抑制 |
| 🌐 **阿里云 Maven 镜像** | 所有仓库优先走阿里云镜像，内网构建注意镜像可用性 |
| 🔐 **Jetty 8.1.22 本地 JAR** | Jetty 以 `files('src\\main\\lib\\*.jar')` 引入，非 Maven 依赖，升级需手动替换 |
| 🔗 **4thline.org Maven 仓库** | `http://4thline.org/m2` 使用 HTTP（非 HTTPS），已配置 `allowInsecureProtocol = true` |
| 🔄 **缓存过期 BUG** | FileCache 注释标注：从不过期调整为过期时部分缓存文件清理不掉 |
| 🔇 **CLOSE_WAIT** | OKHttpClient readTimeout=1天可能导致连接泄漏，需关注 |
| 🎬 **VLC 缓存** | VideoPlayerActivity 网络缓存 30s，50MB 上限，弱网播放注意调整 |

## 修改红线

- ❌ 不改 `com.tingfeng` 包前缀（与第三方库 `tingfengutil-java-base` 同命名空间）
- ❌ 不改 WebView JS Bridge 签名（已暴露给前端页面）
- ❌ 不移除 `local.properties`（含 SDK 路径）

## 关键文件索引

| 文件 | 位置 | 用途 |
|------|------|------|
| 应用入口 | `app/src/main/.../controller/MainActivity.java` | 启动 Activity，配置 WebView |
| 配置页面 | `app/src/main/assets/page/index.html` | WebDAV 账号配置页面 |
| 内容页面 | `app/src/main/assets/page/content.html` (565行) | 文件浏览/搜索/播放/投屏页面 |
| 前端工具 | `app/src/main/assets/page/tingfeng-tools.js` | JS 异步转同步工具 |
| WebDAV 核心 | `.../support/WebdavClientContext.java` | 列出文件、读取流、启动本地代理 |
| HTTP 服务器 | `.../uil/HttpServer.java` | 嵌入式 Jetty 的 Range 分片服务 |
| 视频播放 | `.../controller/VideoPlayerActivity.java` | VLC 播放器封装 |
| DLNA 投屏 | `.../uil/DLNAUtil.java` | UPnP 设备发现和推流 |
| 配置文件 | `app/build.gradle` | 所有依赖和构建配置 |
| 前端库 | `assets/page/zepto.min.js`, `frozen.2.0.0.css` | 前端框架 |

## 环境要求

| 项目 | 版本/路径 |
|------|-----------|
| Android SDK | `Android SDK (local path via local.properties; never commit)`（见 `local.properties`） |
| Gradle | 8.7（wrapper 分发，腾讯云镜像） |
| JDK | 17+（AGP 8.5.2 需要 JDK 17+，但编译目标为 Java 8） |
| Android API | 24 (min) ~ 36 (target) |
| 构建工具 | Android SDK Build-Tools 36.1.0 |
