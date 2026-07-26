# 代码风格

## 命名规范

| 类别 | 规范 | 示例 |
|------|------|------|
| 类名 | PascalCase | `MainActivity`, `RemoteFileInfoConverter` |
| 方法名 | camelCase | `readConfig()`, `startCachedServer()` |
| 常量 | UPPER_SNAKE_CASE | `DLAN_MULTI_CAST_IP`, `BLOCK_SIZE` |
| 变量 | camelCase | `webdavConfig`, `currentPath` |
| 包名 | `com.tingfeng.webdav.client.{layer}` | `com.tingfeng.webdav.client.controller` |
| 接口常量 | 使用 `interface` 而非 `class` | `public interface WebdavConstant { ... }` |

## 格式约定

- 缩进：4 个空格
- 大括号：类/方法声明大括号同行，控制语句大括号同行（K&R 变体）
- 行宽：未显式约束，部分行超 150 字符
- 引号：双引号 `"` 为主，单引号 `'` 用于字符
- 编码：UTF-8

## 各层精简示例

**Bean (POJO)** — 手动 getter/setter，无 Lombok：
```java
public class WebdavConfig {
    private String userName;
    public String getUserName() { return userName; }
    public void setUserName(String userName) { this.userName = userName; }
}
```

**Controller (Activity)** — extends Activity，@JavascriptInterface 暴露给 WebView：
```java
public class MainActivity extends Activity {
    @JavascriptInterface
    public String readConfig() throws IOException { ... }
}
```

**支持层** — 单例/静态工厂，synchronized + double-check 并发控制：
```java
public class WebdavClientContext {
    private static Sardine sardine;
    private Sardine getSardine() throws IOException {
        if(this.sardine == null) {
            synchronized (WebdavClientContext.this) { ... }
        }
    }
}
```

**工具类** — 纯静态方法集合：
```java
public class OKHttpUtil {
    public static OkHttpClient getClient(String username, String password) { ... }
    public static Response getResponse(String url, ...) throws IOException { ... }
}
```

## 注释风格

- 方法注释以 `/** ... */` 文档注释为主，`@param` / `@return` 可选
- 行内注释用 `//`
- 少量注释，多为中文
- 部分方法无注释

## 特殊约定

- **Lombok 已注释禁用**：`build.gradle` 中 Lombok 插件和依赖均被注释
- **接口常量模式**：`WebdavConstant` 用 `interface` 定义常量（反模式但属故意）
- **双重检查锁**：多处使用 `synchronized` + 二次判空（OKHttpUtil、WebdavClientContext）
- **JSON 序列化**：统一使用 FastJSON（`@JSONField` 注解控制日期格式）
- **Hutool 大量使用**：文件操作(FileUtil)、HTTP(SimpleServer)、加密(SecureUtil)、线程(ThreadUtil) 等
- **Java 8 风格**：Stream API、Lambda 表达式、Optional 广泛使用
- **字段默认 public static final**：接口中的常量为默认 `public static final`

## 风格不一致（待确认）

- `WebdavConstant` 使用 `interface` 而非 `final class` + private 构造器存放常量（当前无人问津该模式）
- 命名差异：`globleWebdavConfig`（拼写错误应为 `global`）— 但整个代码库统一使用该拼写，属故意命名
