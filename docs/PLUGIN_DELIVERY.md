# 插件下发、加载与可观测性

本文描述宿主侧插件包管理：按服务端配置加载、下载（超时/断点续传/重试）、磁盘配额与清理，以及统一的
可观测性接口。实现位于 `x2c-plugin-loader`（纯 Java，可在 JVM 上测试）和 `x2c-plugin-runtime`
（Android 门面 `X2cPluginManager`），监控接口位于 `x2c-runtime`（`X2cMonitor`）。

## 原则

- **以服务端为准。** SDK 不定义、也不调用配置接口。宿主自己请求并解析配置，把结果转成
  `PluginSpec` 交给 SDK。本次启动的配置返回之前不加载任何插件。
- **超时兜底只认同一宿主版本。** 配置请求明确超时后，宿主可以调用 `applyTimeoutFallback()`，复用服务端
  上一次为**当前宿主 versionCode** 确认过的版本；宿主升级后兜底不生效，直到服务端重新应答。
- **进程内不替换。** 已加载的插件不会被热替换；配置给出更新版本时只下载并暂存，状态为
  `PENDING_RESTART`，下次冷启动生效。
- **回滚、停用是服务端动作。** 回滚时把已知可用的内容用**更高的 versionCode** 重新签名下发；停用时从配置
  中移除。客户端拒绝降级和“相同 versionCode、不同内容”，不做本地崩溃回滚。
- **完整性不依赖传输层。** 下载器可以替换，但签名、ABI、版本单调性、SHA-256、大小和配额检查都在 SDK
  内部完成。

## 接入

```java
// Application.onCreate，X2C.init(...) 之后
X2cPluginManager.initialize(this, PluginRepository.Config
        .builder(publisherPublicKey, X2cPluginManager.hostVersionCode(this))
        // 可选：替换为业务自己的网络栈，默认是 HttpURLConnection
        .downloader(new OkHttpPluginDownloader(okHttpClient))
        .build());

// 业务自己的配置请求返回后（任意线程）
List<PluginSpec> specs = new ArrayList<>();
for (ServerPlugin item : response.plugins) {
    specs.add(PluginSpec.builder(item.descriptorBytes, item.signatureBytes, item.payloadUrl)
            .expect(item.pluginId, item.versionCode)   // 与描述文件交叉校验
            .payloadSize(item.size)                     // 可选，用于提前做配额判断
            .entryClassName(item.entryClass)            // 可选，签名目录中的固定入口类
            .build());
}
X2cPluginManager.get().applyConfig(specs, result -> {
    // 主线程回调：result.outcomes 中每个插件为 READY / PENDING_RESTART / FAILED
    refreshPluginEntrances();
});

// 仅当配置请求明确超时
X2cPluginManager.get().applyTimeoutFallback();

// 打开插件页面（任意线程）：按需加载，路由由插件注解声明，见接入指南 3.4
X2cRouter.open(context, "x2c://" + pluginId + "/home", X2cRouter.Options.builder()
        .waitForReadyMs(3000).callback(callback).build());
```

`load()` 会重新校验已安装载荷的签名与摘要（带 so 时同时校验并在必要时恢复已解压的 so）、创建独立
`PluginClassLoader`、安装组件注册表，并在配置了入口类时注册该模块的 X2C 资源；同一插件重复调用直接返回已加载实例。配置返回前、或配置未包含该插件时，
`load()` 抛出 `NOT_CONFIGURED`。

系统从最近任务或进程死亡后恢复插件页面时，如果插件尚未加载，容器会直接关闭并上报
`x2c.plugin.container.restore`，用户回到宿主界面；宿主在加载完成后再重新路由。

## 配置项与默认值

| 配置 | 默认值 | 说明 |
|---|---|---|
| `connectTimeoutMs` | 15 s | 建连超时 |
| `readTimeoutMs` | 30 s | 两次收到数据之间的最长停顿 |
| `totalTimeoutMs` | 120 s | 单个载荷全部尝试（含退避）的总时限 |
| `maxAttempts` | 3 | 网络错误、5xx/408/429、摘要不符时重试；断点续传 |
| `retryBackoffMs` | 1 s | 首次重试等待，之后翻倍 |
| `maxPayloadBytes` | 64 MB | 单个载荷上限 |
| `diskQuotaBytes` | 256 MB | 整个插件存储（含未完成下载）上限 |
| `minFreeSpaceBytes` | 50 MB | 下载后磁盘至少保留的空间 |
| `allowCleartext` | false | 是否允许 `http://`，仅用于本地测试 |

## 存储与清理

载荷保存在 `files/x2c-plugins/<pluginId>/<versionCode>-<versionName>/`，写入前即设为只读并 fsync，
旁边保存签名描述文件和签名；载荷带 so 时，当前进程 ABI 的 so 解压到同目录的 `lib/<abi>/`（只读，计入
`diskQuotaBytes`，随版本目录一起清理）；`versions.properties` 记录每个插件已接受的最高版本；`.downloads/` 保存可续传
的未完成文件；`confirmed.properties` 记录服务端为当前宿主版本确认过的插件，供超时兜底使用。

每次应用配置时先清理：只保留本次配置中的版本、本进程已加载的版本，以及本进程此前激活的版本（避免与
并发的 `load()` 冲突）；其余版本目录、不在配置中的插件和无关的未完成下载全部删除，释放量通过
`x2c.plugin.cleanup` 上报。

## 自定义下载器

实现 `PluginDownloader.open(Request)`：从 `request.offset` 开始返回数据（HTTP Range），`Response`
中给出实际起始位置（服务端忽略 Range 时为 0）和总长度（未知为 -1）。意外的 HTTP 状态抛出
`PluginDownloader.HttpStatusException`。下载器只负责搬运字节，重试、时限、大小、配额与校验仍由 SDK 执行。
仓库中的 `AssetPluginDownloader`（fixture）是一个最小示例。

## 可观测性

```java
X2cMonitor.addListener(event -> crashReporter.log(event.name, event.status, event.errorCode,
        event.pluginId, event.versionCode, event.durationMs, event.attributes, event.error));
X2cMonitor.setAttributeProvider(() -> Collections.singletonMap("channel", BuildConfig.CHANNEL));

// 宿主或插件的自定义上报，走同一通道
X2cMonitor.report(X2cEvent.builder("biz.checkout.open").success()
        .plugin("com.example.checkout", 12).attribute("entry", "banner"));
```

监听器在上报线程同步执行（常见为下载线程或主线程），应尽快返回；监听器或属性提供者抛出的异常会被吞掉，
不会影响被观测的流程。`X2cMonitor` 位于宿主持有、parent-first 的 `x2c-runtime`，插件代码同样可以调用。

| 事件 | 说明 |
|---|---|
| `x2c.plugin.config` | 一次配置应用：configured / ready / pendingRestart / failed 计数与耗时 |
| `x2c.plugin.download` | 下载成功（attempts、bytes、resumedFrom）或失败 |
| `x2c.plugin.install` | 校验后写入存储；载荷带 so 时附带 `nativeAbi` |
| `x2c.plugin.verify` / `x2c.plugin.sync` | 已安装载荷被篡改、元数据校验失败等 |
| `x2c.plugin.cleanup` | 清理释放的字节数 |
| `x2c.plugin.fallback` | 超时兜底激活的插件数，或宿主版本变化导致兜底失效 |
| `x2c.plugin.load` | 加载成功/失败与耗时 |
| `x2c.plugin.container.restore` | 系统恢复插件页面时插件不可用，容器已关闭 |
| `x2c.activity.unsupported_api` | 工具类通过 `Activity` 类型调用了代理表之外的 API |
| `x2c.image.load` | 插件图片加载失败 |
| `x2c.router.open` | 路由打开结果（target、path、耗时、失败错误码） |

失败事件的 `errorCode`（`X2cEvent.ErrorCodes`）：`CONFIG_INVALID`、`NOT_CONFIGURED`、
`HOST_VERSION_CHANGED`、`SIGNATURE_INVALID`、`ABI_MISMATCH`、`DOWNGRADE_REJECTED`、`VERSION_REUSED`、
`DOWNLOAD_HTTP`、`DOWNLOAD_IO`、`DOWNLOAD_TIMEOUT`、`DOWNLOAD_CANCELLED`、`DIGEST_MISMATCH`、
`PAYLOAD_TOO_LARGE`、`DISK_QUOTA`、`DISK_SPACE`、`INSTALL_IO`、`INSTALLED_PAYLOAD_INVALID`、
`NATIVE_ABI_UNSUPPORTED`、`NATIVE_LIBRARY_INVALID`、`LOAD_FAILED`、
`CONTAINER_RESTORE_FAILED`、`UNSUPPORTED_ACTIVITY_API`、`IMAGE_LOAD_FAILED`、`ROUTE_INVALID`、
`ROUTE_NOT_FOUND`、`ROUTE_INTERCEPTED`、`ROUTE_WAIT_TIMEOUT`、`ROUTE_LAUNCH_FAILED`。服务端可以按
`pluginId + versionCode + errorCode` 聚合，作为回滚和停用的依据。

## Native so

so 随载荷 JAR 的 `lib/<abi>/` 下发，不需要额外的配置字段或下载地址：签名描述文件中的载荷 SHA-256 已经
覆盖它。宿主侧无需改动接入代码，`X2cPluginManager` 会按当前进程 ABI 解压并把目录交给插件
ClassLoader。需要注意：

- 服务端按宿主的**进程 ABI** 决定是否下发；载荷里没有可用 ABI 时该插件为 `FAILED`
  （`NATIVE_ABI_UNSUPPORTED`），已下载的文件不会被接受；
- 自行使用 `PluginRepository` 的宿主需要通过三参数构造函数传入 `NativeAbis.ofProcess(context)`，
  否则带 so 的载荷一律被拒绝；
- native 崩溃不会产生 `X2cMonitor` 事件，需由宿主的 native 崩溃平台按 so 路径归因。

构建规则与使用约束见[接入指南 2.7](INTEGRATION_GUIDE.md#27-native-sojni)，设计见
[架构 6.5](ARCHITECTURE.md#65-native-库)。

## 底层接口

`SignedPluginInstaller.install(...)` 仍然可用，适合自行管理下发的宿主；它与 `X2cPluginManager` 共用同一个
`PluginStore`，并会把旧版本保存在 SharedPreferences 中的已接受版本记录迁移过来，防降级保护不会因升级 SDK
而丢失。

## 验证

- `:x2c-plugin-loader:repositoryTest`：本地 HTTP 服务端上的端到端测试，覆盖下载、复用已安装载荷、
  断线后 Range 续传、篡改载荷、总时限、降级/版本复用/签名/ABI 拒绝（均不发起下载）、配额与大小上限、
  清理与 `PENDING_RESTART`、同宿主版本兜底与宿主升级后兜底失效、配置前不可加载、明文 HTTP 拒绝、
  HTTP 错误，以及监听器异常隔离和公共属性合并；native so 的按 ABI 解压、只读、篡改/缺失/多余文件的
  恢复、进程 ABI 切换、无可用 ABI 与非法条目拒绝。
- fixture 宿主通过 `X2cPluginManager` 加自定义 `AssetPluginDownloader` 下发两个插件，覆盖安装与升级
  （旧记录迁移、复用已安装载荷）两条路径。
