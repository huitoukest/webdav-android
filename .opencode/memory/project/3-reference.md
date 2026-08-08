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

## 修改红线

- ❌ 不改 `com.tingfeng` 包前缀（与第三方库 `tingfengutil-java-base` 同命名空间）
- ❌ 不移除 `local.properties`（含 SDK 路径）
- ⚠️ 项目已完全原生化（2026-08）：UI 层为原生 View（登录表单 + RecyclerView 内容页 + 播放 Dialog），`assets/page/` 与 `JsUtil.java` 已删除，**禁止回退到 WebView/JS Bridge 方案**

## 关键文件索引

| 文件 | 位置 | 用途 |
|------|------|------|
| 应用入口 | `app/src/main/.../controller/MainActivity.java` | 启动 Activity：登录表单 + 内容页（RecyclerView/搜索/播放 Dialog） |
| 内容控制器 | `.../controller/ContentController.java` | 文件列表/播放/投屏业务，通过 `ContentCallback` 驱动 UI |
| 登录表单 | `app/src/main/res/layout/activity_main.xml` | 原生登录表单（云盘/账号/密码/地址） |
| 内容页布局 | `app/src/main/res/layout/activity_content.xml` | 搜索框 + 文件列表 + loading 遮罩 |
| 列表项 | `app/src/main/res/layout/item_file_list.xml` | 文件/目录行 |
| 播放弹窗 | `app/src/main/res/layout/dialog_play.xml` | 网络播放/复制/投屏设备/关闭 |
| WebDAV 核心 | `.../support/WebdavClientContext.java` | 列出文件、读取流、启动本地代理 |
| HTTP 服务器 | `.../uil/HttpServer.java` | 嵌入式 Jetty 的 Range 分片服务 |
| 视频播放 | 外部 VLC App | via PlayerLauncher.play() |
| DLNA 投屏 | `.../uil/DLNAUtil.java` | UPnP 设备发现和推流 |
| 配置文件 | `app/build.gradle` | 所有依赖和构建配置 |

## 环境要求

| 项目 | 版本/路径 |
|------|-----------|
| Android SDK | `Android SDK (local path via local.properties; never commit)`（见 `local.properties`） |
| Gradle | 8.7（wrapper 分发，腾讯云镜像） |
| JDK | 17+（AGP 8.5.2 需要 JDK 17+，但编译目标为 Java 8） |
| Android API | 24 (min) ~ 36 (target) |
| 构建工具 | Android SDK Build-Tools 36.1.0 |
