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
  中移除。客户端拒绝降级和“相同 versionCode、不同内容”，不做本地崩溃回滚；连续崩溃的版本或页面只会在本地
  熔断（见“崩溃熔断”），不会切换到其他版本。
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
    try {
        specs.add(PluginSpec.builder(item.descriptorBytes, item.signatureBytes, item.payloadUrl)
                .expect(item.pluginId, item.versionCode)   // 与描述文件交叉校验
                .payloadSize(item.size)                     // 可选，用于提前做配额判断
                .entryClassName(item.entryClass)            // 可选，签名目录中的固定入口类
                .build());
    } catch (PluginException invalid) {
        // 逐条捕获：一条坏配置不应影响其他插件
        report(item.pluginId, invalid.errorCode, invalid);
    }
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

`loadAsync()`（路由也使用它）在后台线程校验载荷、在主线程安装，避免大载荷的摘要计算卡住主线程；`load()` 是同步版本。
两者都会重新校验已安装载荷的签名与摘要（带 so 时同时校验并在必要时恢复已解压的 so）、创建独立
`PluginClassLoader`、安装组件注册表，并在配置了入口类时注册该模块的 X2C 资源；同一插件重复调用直接返回已加载实例。配置返回前、或配置未包含该插件时，
加载以 `NOT_CONFIGURED` 失败。

`applyConfig(null, …)` 表示宿主没有拿到可用的配置：只上报 `CONFIG_INVALID`，不改变任何状态；空列表才表示停用
全部插件。`initialize()` 重复调用返回已有实例并上报，新的 Config 被忽略。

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
| `crashGuard` | 3 次 / 24 h | 连续崩溃熔断的次数与冷却时间，默认开启，次数为 0 时关闭 |
| `allowCleartext` | false | 是否允许 `http://`，仅用于本地测试 |

## 崩溃熔断

SDK 能兜住自身异常，但兜不住插件业务代码在页面 `onCreate` 里抛出的异常、so 崩溃和 ANR。为避免一个坏版本让用户
反复闪退，`PluginCrashGuard` 在两个窗口内各写一个标记文件：插件加载期间，以及每个页面从创建到首帧获得焦点期间。
下次启动发现残留标记，说明上个进程死在该窗口内：

- 同一版本的同一范围（“加载”或某个页面）连续 3 次（可配）后熔断 24 小时：加载或打开以 `PLUGIN_CRASH_BLOCKED`
  失败，路由走 `onFailed`，宿主可展示 H5 兜底。冷却后放行一次，再崩则重新熔断；
- 按页面计数：某个详情页必崩时，同插件的其他页面不受影响；成功打开一次即清零；
- 新 versionCode 不受旧版本记录影响，服务端修复后立即生效；
- 每次残留标记都会上报 `x2c.plugin.crash_guard`，可用于发现 so 崩溃。监听器注册之前的失败事件会
  缓存（最多 32 条）并补发给第一个监听器。

窗口之外的崩溃（如点击事件、异步回调）不计入，仍由宿主崩溃平台归因后在服务端停用。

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
| `x2c.plugin.crash_guard` | 上个进程死在插件加载或页面打开期间（`PLUGIN_CRASHED`），或已达到熔断次数（`PLUGIN_CRASH_BLOCKED`） |
| `x2c.api.misuse` | SDK 接口使用错误（`api` 属性为入口名），调用已被忽略或降级；相同问题每进程上报一次 |
| `x2c.resource.missing` | 按名称取的资源、布局或控件不存在；上报后抛出异常 |
| `x2c.plugin.activity` | 直接调用 `PluginActivityManager` 时插件未安装或页面不存在，未打开页面 |
| `x2c.plugin.theme` | 宿主登记的 themeKey 对应样式不可用，未注册 |
| `x2c.plugin.container.slots` | 单实例容器用尽，页面以 `standard` 打开；或 slot 记录读写失败 |
| `x2c.theme.attribute` | 布局引用的 `?android:attr/` 在当前主题中缺失，已用系统默认值（每个属性每进程一次） |
| `x2c.plugin.container.restore` | 系统恢复插件页面时插件不可用或页面已熔断，容器已关闭 |
| `x2c.plugin.container.redirect` | 复用的单实例容器收到另一插件页面的 Intent，但目标已不可用，该 Intent 被丢弃 |
| `x2c.plugin.activity.theme` | 插件 `setTheme()` 传入未登记或改变 Window profile 的样式，调用被忽略 |
| `x2c.plugin.service` / `x2c.plugin.receiver` / `x2c.plugin.provider` | 系统投递的 Service 启动/绑定、广播、Provider 调用找不到可用插件组件（未加载或升级后删除），已降级为停止/丢弃/空结果；或 Service 容器用尽、前台类型未声明、返回了不支持的 sticky 值 |
| `x2c.layout.params` | 生成布局的根节点带父容器专属属性，却被 inflate 到未声明 contract 的 parent（如 RecyclerView），只保留了宽高和 margin |
| `x2c.activity.unsupported_api` | 工具类通过 `Activity` 类型调用了代理表之外的 API，已改在宿主容器上执行 |
| `x2c.image.load` | 插件图片加载失败 |
| `x2c.router.open` | 路由打开结果（target、path、耗时、失败错误码） |

失败事件的 `errorCode`（`X2cEvent.ErrorCodes`）：`CONFIG_INVALID`、`NOT_CONFIGURED`、
`HOST_VERSION_CHANGED`、`SIGNATURE_INVALID`、`ABI_MISMATCH`、`DOWNGRADE_REJECTED`、`VERSION_REUSED`、
`DOWNLOAD_HTTP`、`DOWNLOAD_IO`、`DOWNLOAD_TIMEOUT`、`DOWNLOAD_CANCELLED`、`DIGEST_MISMATCH`、
`PAYLOAD_TOO_LARGE`、`DISK_QUOTA`、`DISK_SPACE`、`INSTALL_IO`、`INSTALLED_PAYLOAD_INVALID`、
`NATIVE_ABI_UNSUPPORTED`、`NATIVE_LIBRARY_INVALID`、`LOAD_FAILED`、
`CONTAINER_RESTORE_FAILED`、`CONTAINER_REDIRECT_FAILED`、`THEME_REJECTED`、`COMPONENT_UNAVAILABLE`、
`UNSUPPORTED_COMPONENT_API`、`CONTAINER_POOL_EXHAUSTED`、`PLUGIN_CRASHED`、`PLUGIN_CRASH_BLOCKED`、
`THEME_ATTRIBUTE_MISSING`、`API_MISUSE`、`RESOURCE_MISSING`、`UNSUPPORTED_ACTIVITY_API`、`IMAGE_LOAD_FAILED`、`LAYOUT_PARAMS_FALLBACK`、
`ROUTE_INVALID`、`ROUTE_NOT_FOUND`、`ROUTE_INTERCEPTED`、`ROUTE_WAIT_TIMEOUT`、`ROUTE_LAUNCH_FAILED`、
`INTERNAL_ERROR`。服务端可以按 `pluginId + versionCode + errorCode` 聚合，作为回滚和停用的依据。

异常处理约定：

- **接入错误**（未 init 就使用、空参数、线程错误、重复或冲突的注册、非法配置值）在任何构建里都不抛出。这类代码可能藏在只有
  部分用户会走到的分支里（例如同意隐私协议后才 init），因此统一上报 `x2c.api.misuse` / `API_MISUSE`、打印 error 日志，并返回
  安全结果：
  - 未调用 `X2C.init`：有 Context 可用时自动绑定当前 Application（没有插件主题），宿主之后的 `init` 会取代它；生命周期回调延迟到
    绑定后注册；
  - 未调用 `X2cPluginManager.initialize`：`get()` 返回一个拒绝所有插件的替身，加载结果为 `NOT_CONFIGURED`；
  - `load()` 在非主线程调用：抛出其声明的 `PluginException`；`awaitLoadable()` 自动切到主线程；
  - 配置值非法时保留默认值；公钥为空时拒绝所有载荷，不会放行；
- **名称不存在**（`getString("xxx")`、布局、图片元数据、`requireView` 等）是页面代码的 bug：所有构建都先上报 `x2c.resource.missing` /
  `RESOURCE_MISSING`，再抛出带名称的异常，与 Android 原生一致。SDK 不编造空值或替身控件，避免掩盖问题、让业务带着错误数据
  继续执行。写死的名字在打包时就会检查（见[接入指南 2.3](INTEGRATION_GUIDE.md#23-资源与布局)），可选资源用 `hasResource`/`findIdentifier` 判断；`X2cImages.load` 找不到图片时走 `onFailure`；
- **取决于下发内容、宿主主题、系统版本或磁盘的失败**一律不抛出：`PluginActivityManager`、`PluginServiceManager`、
  `PluginReceiverManager` 的公开入口找不到插件组件时上报并返回空结果，需要结果的调用方使用 `X2cRouter`；
- **安全校验**（签名、摘要、降级、版本复用、ABI）始终 fail closed，以 `PluginException` 和失败结果返回，不会崩溃；
- **系统驱动的入口**（进程恢复、排队广播、跨进程 Provider 调用、Service 重启）和**外部数据**（磁盘记录、服务端
  配置、下载响应、宿主注入的下载器/图片加载器）不会把 SDK 异常抛进宿主，而是降级并上报上表中的稳定错误码；
  无法归类的意外异常上报 `INTERNAL_ERROR` 并带上原始 cause；
- **插件业务代码自身抛出的异常**（`onCreate`、`onReceive`、Provider 方法等）与原生组件一致地向上传播，SDK 不吞掉；
- `X2cMonitor` 监听器或属性提供者抛出的任何异常（包括 `LinkageError`）都会被隔离，只有 VM 资源耗尽类错误会继续抛出；
  监听器内部同步再次 `report()` 的事件会被丢弃以避免递归。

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
