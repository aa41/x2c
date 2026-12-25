# 真机自测提示词（交给执行 agent）

把下面分隔线以内的内容整段复制给执行 agent。它只负责测试和报告，不改产品代码。

---

你在 x2c-plugin 仓库根目录（分支 `feat/production-hardening`）执行真机自测。改动前的基线提交是 `125519c`。目标：证明
SDK 自身的问题不会让宿主崩溃、ANR 或卡死，并且每次降级都有可观测事件。

## 规则

1. 不修改 `x2c-*/src/main`，不提交、不推送、不 `git stash/reset/checkout`。发现问题只记录复现步骤和日志，不顺手修。
2. 探针只放在 `fixtures/consumer/src/debug/`，确需临时改动的其他文件先备份。结束后全部还原，用 `git status` 与开始时对比。
3. 手机是机主的个人设备。只操作 `dev.x2c.fixture.consumer`；系统安装确认框、权限框、锁屏由机主处理，不要代点，也不要
   关闭安装校验。前台不是本应用时停止注入输入。结束后询问机主是否卸载 demo。
4. 没跑的用例写“未执行”和原因，不要推断为通过。失败时贴原始日志。

## 环境

- `export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`；adb 在 `~/Library/Android/sdk/platform-tools/`。
- 仓库脚本依赖 `rg`，本机没有：建一个内容为 `exec grep -E "$@"` 的同名脚本放进 PATH。
- 构建：`bash scripts/verify-demo-suite.sh`；安装 `fixtures/consumer/build/outputs/apk/debug/consumer-debug.apk`。
- 改了插件载荷（`fixtures/producer*`）就要提升 `fixtures/consumer/build.gradle.kts` 里对应的 `*ShowcaseVersionCode`，否则会因
  `VERSION_REUSED` 被拒绝，这是预期行为。
- 插件 ID：`DynamicLibraryLoader.COMPONENT_PLUGIN_ID`、`LAYOUT_PLUGIN_ID`。等 `DynamicLibraryLoader.state()` 变为 `READY` 再测。
- 设备：现有真机为 API 37。请再覆盖 API 21/23、26、30、33、34、35 中能拿到的版本（模拟器即可），注明每条用例跑在哪些版本上。

## 判定标准

每条用例都要同时满足：进程 PID 不变（崩溃循环用例除外）；logcat 无 `FATAL EXCEPTION`、无 ANR、无
`ForegroundServiceDidNotStartInTimeException`；出现表中的事件。事件通过 `X2cMonitor.addListener` 打印
`name / errorCode / attributes`；监听器注册前的失败事件会补发给第一个监听器。

## A. 基线回归

A1. `bash scripts/verify-plugin-showcases.sh`，第 1～3 阶段必须全部通过。
A2. 第 4 阶段（LayoutInflater 差分）在小数密度设备上已知失败：密度 248 的真机约有 39 处 `textSize` 取整差异，另有
`typefaceStyle`、`bounds` 等差异，`CalendarView` 在系统控件内部抛 NPE。请在基线代码（`git worktree` 检出 `125519c`）和当前代码上
各跑一次并比较差异行，**两边一致即视为非回归**；再在整数密度（320 或 480）设备上跑一次。

## B. 组件缺失与容量

| # | 操作 | 预期 |
|---|---|---|
| B1 | `PluginActivityManager.startActivity(ctx, "missing.plugin", "x.Y")`，以及已安装插件里不存在的类名 | 直接返回；`x2c.plugin.activity` / `COMPONENT_UNAVAILABLE` |
| B2 | 对不存在的插件调用 `startService`、`stopService`、`bindService`、`sendBroadcast` | 分别为 `null`、`false`、`false`、直接返回；除 `stopService` 外均上报 `COMPONENT_UNAVAILABLE` |
| B3 | `bindService` 返回 `false` 后对同一 connection 调用 `unbindService` | 不抛异常 |
| B4 | 同一 connection 连续绑定同一插件 Service 两次，再解绑一次 | 绑定均为 `true`；解绑后 Service 销毁 |
| B5 | 临时把 `PluginActivityManager.SLOTS_PER_LAUNCH_MODE` 改为 1，重跑 A1 第 1～3 阶段，随后还原 | 全部通过 |
| B6 | 同 B5，先打开一个 singleTask 插件页面并保留，再打开另一个 singleTask 页面（fixture 只有一个，需临时新增） | 第二个页面以 standard 打开；`CONTAINER_POOL_EXHAUSTED` |
| B7 | 插件 Activity 内 `startActivities(new Intent[]{插件页A, 插件页B})` | B 显示，返回后是 A |
| B8 | 临时加入 9 个插件 Service：依次启动并停止；再同时保持 9 个运行 | 依次执行全部成功；同时运行时第 9 个返回 `null` 并上报 `CONTAINER_POOL_EXHAUSTED` |

## C. 前台服务（重点 API 26、30、34、35）

| # | 操作 | 预期 |
|---|---|---|
| C1 | API 34+，容器 Service 未声明 `foregroundServiceType`，对插件 Service 调用 `startForegroundService` | 返回 `null`；`UNSUPPORTED_COMPONENT_API` |
| C2 | debug Manifest 给 `PluginContainerServices$Slot7` 声明 `shortService` 和 `FOREGROUND_SERVICE` 权限；直接 `startForegroundService` 该容器，extra `dev.x2c.plugin.service.FOREGROUND=true`，不经过插件路由 | 上报 `COMPONENT_UNAVAILABLE`；**等待 15 秒**进程仍在 |
| C3 | 给全部 Slot 声明 `shortService`，插件 Service 进入前台后不停止，等待约 3 分钟到限 | `onTimeout` 后 Service 停止，进程仍在 |

## D. 崩溃熔断

| # | 操作 | 预期 |
|---|---|---|
| D1 | 用 `X2C.registerActivityLifecycleCallbacks` 注册回调，在 `onActivityPreCreated`（API 29+）中对 `StandardActivity` 抛异常；每次冷启动都通过路由打开它，直到不再崩溃 | 恰好崩 3 次；之后路由回调 `PLUGIN_CRASH_BLOCKED`，进程不再退出。注意系统可能在崩溃后自动重启应用，按 PID 计数 |
| D2 | D1 熔断后打开同插件的 `SingleTopActivity` | 正常打开 |
| D3 | D1 熔断后提升组件插件 versionCode 重装 | `StandardActivity` 恢复可打开 |
| D4 | 页面 `onCreate` 中弹出 Dialog 并停留，按 Home，再从最近任务划掉；重复 4 次 | 不会熔断 |
| D5 | 在插件 JNI 中触发 native 崩溃（临时改 fixture），时机放在页面 `onCreate` | 同 D1；下次启动有 `x2c.plugin.crash_guard` 事件 |

## E. 路由与加载

| # | 操作 | 预期 |
|---|---|---|
| E1 | `X2cRouter.open` 传入 `null`、空串、`https://a/b`、`x2c://`、非法百分号编码，以及路径重复 50000 次 `/a` 的 URI | 回调 `ROUTE_INVALID`；超长 URI 也可以是 `ROUTE_NOT_FOUND`，但不能崩溃 |
| E2 | 未加载时连点两次入口 | 只加载一次，页面正常 |
| E3 | 用约 50 MB 的载荷（可在签名前塞入大 so）首次打开，抓 Perfetto 或 `dumpsys gfxinfo` | 主线程没有摘要计算；路由打开期间无 ANR |
| E4 | 打开未加载的插件后立即关闭调用页面 | 回调 `ROUTE_LAUNCH_FAILED`，不弹出页面 |
| E5 | `applyConfig(null, cb)`、包含 `null` 元素的列表、重复 `initialize` | 上报 `CONFIG_INVALID`；已加载插件不受影响；`initialize` 返回同一实例 |
| E6 | 用 `run-as` 篡改已安装载荷、写坏 `versions.properties` 与 `confirmed.properties` 后冷启动 | 载荷损坏会重新下载；版本记录损坏时插件 `FAILED`（`INSTALL_IO`）；宿主正常启动 |
| E7 | 下载中断网、切换网络、杀进程，再启动 | 断点续传成功或返回明确错误码 |

## F. 恢复与配置变化

| # | 操作 | 预期 |
|---|---|---|
| F1 | 打开插件页面，按 Home，`adb shell am kill <包名>`，从最近任务恢复 | 容器关闭并回到宿主；`CONTAINER_RESTORE_FAILED` |
| F2 | 开启“不保留活动”，在插件多层页面间前进、返回、旋转、切换深色模式和字体大小 | 状态保留，无崩溃 |
| F3 | 分屏、折叠屏展开与收起、画中画 | 无崩溃 |
| F4 | API 26 上在透明插件页面调用 `setRequestedOrientation` | 被忽略；`UNSUPPORTED_COMPONENT_API` |

## G. 资源、主题与宿主环境

| # | 操作 | 预期 |
|---|---|---|
| G1 | `HostApplication` 临时登记不存在的样式名 `activityTheme("probe.missing.v1", "NoSuchStyle")` | 启动正常；`x2c.plugin.theme` / `THEME_REJECTED`；其他插件正常 |
| G2 | `X2cThemeAttributes.color(ctx, 0x0101fff0, "bogus")` | 返回 0；`THEME_ATTRIBUTE_MISSING`，同名只上报一次 |
| G3 | 宿主加入 plurals 资源，用 `X2C.resources(applicationContext).plural(...)` 取 ONE / FEW / OTHER，系统语言分别为英语、中文、俄语 | 文案符合各语言复数规则，不抛异常 |
| G4 | 插件内调用 `ActivityApiBridge.requireFrameworkActivity(activity, "getFragmentManager()")` | 返回宿主容器；`UNSUPPORTED_ACTIVITY_API` |
| G5 | 查询 `content://<包名>.x2c.plugin.provider/a/b/c`，并对它执行 `call()` | 均返回 `null`；`COMPONENT_UNAVAILABLE` |
| G6 | 临时为 release 开启 `isMinifyEnabled` 与资源裁剪，安装后重跑 A1 第 1～3 阶段 | 全部通过 |
| G7 | 如有加固工具，对加固包重跑 A1 与 D1 | 全部通过；没有则写“未执行” |

## H. 接入错误不崩溃

| # | 操作 | 预期 |
|---|---|---|
| H1 | 临时让 `HostApplication` 用本地开关跳过 `X2C.init` 和 `X2cPluginManager.initialize`，启动后打开普通页面、调用 `X2C.resources(activity)`、`X2cPluginManager.get().loadAsync(...)`、`X2cRouter.open(...)` | 不崩溃；自动绑定 Application；插件入口回调 `NOT_CONFIGURED`；`API_MISUSE` |
| H2 | H1 之后在页面里补调 `X2C.init(app, hostConfig)` 与 `initialize` | 插件可以正常下发、加载、打开 |
| H3 | 在 `X2C.init` 之前注册生命周期回调，再 init | init 后能收到回调 |
| H4 | 两次 init 传入不同主题配置；重复注册同一 host route 到不同 Activity | 以首次为准；`API_MISUSE` |
| H5 | 子线程调用 `load()`；子线程调用 `awaitLoadable()` | 前者抛受检的 `PluginException`；后者在主线程回调 |
| H6 | debug 包和 release 包各一次：插件页面 `onCreate` 里调用 `getString("typo")`；另测 `requireView` 不存在的 id | 两种包行为一致：先有 `RESOURCE_MISSING` 事件，再抛出含资源名的异常；连续 3 次后该页面被熔断 |
| H7 | `hasResource("typo", "string")`、`findIdentifier("typo", "string")`；`loadImage` 不存在的图片 | 返回 `false`、`0`；图片回调 `onFailure`，不崩溃 |
| H8 | API 21/22 上插件页面调用 `requestPermissions` | 异步收到 `onRequestPermissionsResult` |
| H9 | 宿主 Manifest 不声明 `FOREGROUND_SERVICE`，插件调用 `startForegroundService`（API 28+） | 返回 `null`；`UNSUPPORTED_COMPONENT_API` |

## I. 两种模式一致性与编译产物（本轮新增）

| # | 操作 | 预期 |
|---|---|---|
| I1 | 组件插件页内用 `LayoutInflater.from(this)` 加载布局，对其中 View 调用 `view.getContext().startActivity(new Intent(ctx, StandardActivity.class))` | 正常打开，不抛 `ActivityNotFoundException` |
| I2 | 布局插件“06 运行环境与身份”页 | “LayoutInflater / 容器身份”检查通过 |
| I3 | 单实例页面收到 `onNewIntent` 后不调用 `setIntent`，打印 `getIntent()` | 仍是首次启动的 Intent，与原生一致 |
| I4 | 页面在 `attachBaseContext` 传入英文 `createConfigurationContext`；另测 `applyOverrideConfiguration` | `getResources()` 语言为英文，主题与控件样式正常，页面跳转正常 |
| I5 | 插件 Provider 的 `query` 中 `cursor.setNotificationUri(...)`，页面注册 `ContentObserver` 后 insert | 不抛 `SecurityException`；`onChange` 收到插件自己的 authority；解绑后不再收到 |
| I6 | 用 `registerReceiver` 注册一个继承自已转换基类的 Receiver，并在其中调用 `goAsync()` | 正常执行 |
| I7 | `sendOrderedBroadcast(intent, null)` 两参数重载发给插件 Receiver | 能收到 |
| I8 | 插件页 `ActivityOptions.makeSceneTransitionAnimation(this, view, "x")` 打开另一插件页 | 共享元素动画执行，不崩溃 |
| I9 | `useLevel="false"` 的 ring、`fromDegrees="45"` 的 rotate、只设 `scaleWidth` 的 scale，分别用作 background 和 ImageView src | 与原生 `getDrawable` 显示一致 |
| I10 | 普通模式模块（`x2cEnable=true`）：宿主覆盖同名字符串，并提供 `values-en`、`values-night`；切换语言和深色模式 | 布局与 `X2cResources` 均跟随变化 |
| I11 | `HostApplication` 临时改为 `X2C.init(this)`（不传主题配置），打开未声明 `themeKey` 的插件页 | 使用内置浅色无标题栏主题；声明了 `themeKey` 的插件仍加载失败并上报 |
| I12 | 宿主 `registerBundledRoute` 登记普通模式页面，再用 `x2c://<pluginId>/...` 打开 | 直接打开；`canOpen` 返回 `true`；未登记路径回调 `ROUTE_NOT_FOUND` |
| I13 | 构造超过 64K 方法的插件（API 21 与最新版各一台） | `classes2.dex` 中的类可正常加载 |
| I14 | 在布局插件和普通模式模块中各临时加一个 400 个带样式 `TextView` 的布局（`ScrollView` + `LinearLayout`），打开并滚动到底 | 构建成功；两种模式都显示完整 400 项，顺序和样式正确，无 `VerifyError` |
| I15 | 临时建一个只依赖 `x2c-runtime` 和普通模式 AAR 的宿主（开启 R8），登记随包路由后打开页面，再打开一个未登记的 pluginId | 页面正常打开；后者回调 `NOT_CONFIGURED`，不崩溃；合并后的 Manifest 中没有 `PluginContainer*` 组件 |

## 报告格式

1. 环境表：设备、API、密度、页大小（`adb shell getconf PAGE_SIZE`）、构建类型。
2. 用例表：编号、设备、结果（通过 / 失败 / 未执行）、关键日志一行。
3. 每个失败：最小复现步骤、完整堆栈、是否为改动前已有的问题（在基线提交上复现对比）。
4. 收尾：临时改动已还原的证据（前后 `git status`），以及 demo 是否仍装在手机上。

---
