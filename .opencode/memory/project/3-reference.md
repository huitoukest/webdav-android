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

## 已知问题（外部环境原有，部分播放器会出现）

| 现象 | 触发条件 | 原因 | 归属 | 规避 |
|------|----------|------|------|------|
| 点击进度条后“回跳”到之前的进度 / 落在两点中间 / 播放几秒又跳回原点 | 外部播放器（实测 VLC for Android 3.0.18）上一个 seek 尚未起播（AV1 软解 preroll 约 2～3 秒）时，立即点击下一个进度点 | 播放器输入线程串行处理 seek：第一个 seek 的 preroll 完成瞬间先回显第一个点击点，随后才执行排队的新 seek | **外部环境原有**（播放器自身行为，部分播放器会出现）；App / 本地代理无责：实测代理 2～5ms 返回 206、全缓存命中、无上游请求 | 等画面真正切换后再点击下一点；或换用支持 AV1 硬解 / 异步快速 seek 的播放器 |

> 真机验证（2026-12-22，ColorOS/Android 14 + VLC 3.0.18）：每次 `SET_TIME` 均紧跟真实触摸，代理 Range/Content-Range/字节完全对齐，缓存块与上游逐字节一致；连续点击期间 VLC 的 `Decoder wait done in 3088 ms` 证实为播放器 preroll 排队，非网络/代理卡住。

## 修改红线

- ❌ 不改 `com.tingfeng` 包前缀（与第三方库 `tingfengutil-java-base` 同命名空间）
- ❌ 不删除本机 `local.properties`（Android SDK 路径配置；已被 `.gitignore` 忽略，**禁止提交**）
- ⚠️ 项目已完全原生化（2026-08）：UI 层为原生 View（登录表单 + RecyclerView 内容页 + 播放 Dialog），`assets/page/` 与 `JsUtil.java` 已删除，**禁止回退到 WebView/JS Bridge 方案**
- 🔒 **开源/隐私红线**：禁止把本地任何环境信息、用户私人和私密数据提交入库或上传公网（含 Git 历史）；详见下节「开源与隐私红线」

## 开源与隐私红线（禁止上传公网，含 Git 历史）

> 本项目后续开源：以下信息一旦进入 Git 历史（即使后续删除文件也会残留），即视为泄露，必须从源头杜绝。

1. **本地环境信息（禁止入库 / 上传）**
   - 本机绝对路径（SDK / JDK / Gradle / 仓库路径、用户目录等）、用户名、主机名；
   - 局域网 / 内网 IP 与端口（`192.168.x.x`、`10.x.x.x`、`172.16-31.x.x`、内网 Maven/Nexus 仓库地址）、代理地址；
   - 设备型号 / 序列号 / adb 调试地址、IDE 配置与构建产物（`local.properties`、`.idea/`、`.code/`、`build/`、`*.log`、APK 等）。
2. **用户私人 / 私密数据（禁止入库 / 上传）**
   - WebDAV / 网盘账号、密码、手机号、私人邮箱、Cookie / Token / Authorization / Basic 凭据；
   - 真实文件 URL / 路径 / 文件名 / 目录、播放记录、截图 / 录屏、`config.properties`、缓存与日志。
3. **书写规范**
   - 文档、测试、示例只允许使用占位符（如 `https://example.com/webdav`、`<sdk-path>`、`user@example.com`、`127.0.0.1`）；禁止真实内网地址与私人邮箱；
   - Git 提交身份（author / committer / Signed-off-by）使用中性占位邮箱，不使用私人或公司邮箱。
4. **提交前自查（每次 commit 前）**
   - `git status` + `git diff` 逐项确认变更文件与内容；
   - 敏感词扫描：`git grep -nE "([A-Za-z]:[\\\\/]|192\\.168\\.|10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|@(foxmail|qq|163|gmail)\\.|password|passwd|token|secret|Authorization)"`；
   - 检查提交身份与历史：`git log -p`、`git log --format="%an <%ae> | %cn <%ce>"`；
   - 不得对 `local.properties`、`.code/`、密钥/证书文件使用 `git add -f`；`.gitignore` 中的忽略规则不得删除或失效。
5. **历史已包含敏感信息时的处理**
   - 开源 / 推送前必须重写 Git 历史清除（`git filter-branch` / `git filter-repo`），清理 reflog 与旧对象（`git reflog expire --expire=now --expire-unreachable=now --all && git gc --prune=now`），并 force-push 或重建远端仓库；
   - 仅删除当前文件不算处理，旧提交对象仍可被恢复。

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
| Android SDK | 本机 Android SDK（路径由 `local.properties` 指定，勿提交） |
| Gradle | 8.7（wrapper 分发，腾讯云镜像） |
| JDK | 17+（AGP 8.5.2 需要 JDK 17+，但编译目标为 Java 8） |
| Android API | 24 (min) ~ 36 (target) |
| 构建工具 | Android SDK Build-Tools 36.1.0 |
