# 用户偏好

最后更新: 2026-07-19 14:00

## 已记录偏好

| 领域 | 偏好 | 来源 |
|------|------|------|
| 命名风格 | 接口常量使用 `interface` 而非 `final class` | 代码反模式（`WebdavConstant.java:6`），属于故意设计 |
| 拼写 | `globle` 拼写贯穿全局（非 `global`） | `WebdavClientContext.java` 字段和方法名，全库统一 |
| 依赖管理 | Hutool 5.8.20 为首选工具库，几乎涵盖所有基础操作 | 代码遍布 FileUtil/SecureUtil/HttpUtil 等 |
| 加密偏好 | WebDAV 密码使用 AES 加密存储到 config.properties | `ConfigUtil.java:21` |
| 序列化 | FastJSON 1.2.52 为首选 JSON 库 | 全库统一使用 |
| 第三方库 | 自研 `tingfengutil-java-base:0.2.5` 作为基础工具库 | `build.gradle:69` |
| 构建偏好 | 阿里云 Maven 镜像为默认仓库 | `build.gradle:5-20` |
| 构建配置 | ABI 拆分打包启用，universal APK 同时生成 | `build.gradle:19-27` |
| 线程模型 | 单线程 Event Pool + 双线程 Task Pool 分离 | `AppUtil.java:11-14` |
| 前端方案 | 已完全原生化：原生 View + RecyclerView（2026-08 迁移完成，WebView/HTML 已删除） | `assets/page/` 已删 |

## 历史记录

| 日期 | 内容 | 来源 |
|------|------|------|
| — | 暂无用户交互记录 | — |
