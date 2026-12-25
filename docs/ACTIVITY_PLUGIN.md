# Activity 动态插件设计

## 结论与边界

本文只描述 Activity 子协议。Service、BroadcastReceiver、ContentProvider 的代理、安全边界和验证见
[Android 插件组件协议](PLUGIN_COMPONENTS.md)。插件的 library Manifest 必须保持无业务组件声明，宿主只合并
runtime 预声明的固定非导出代理容器。
Activity 主题同样不从插件 Manifest 读取：`@X2cPluginActivity.themeKey` 与 `windowProfile` 会进入
`activities.json`；前者由宿主 `PluginHostConfig` 映射为真实 style，后者在 framework 创建 Activity 前
选择 `OPAQUE` 或 `TRANSLUCENT` Manifest 容器。normal AAR 中相同注解不生效，
原生 Activity 继续遵循合并后的 Manifest theme。

插件开发代码仍使用正常的 framework 类型：

```java
@X2cPluginActivity(
        launchMode = PluginLaunchMode.SINGLE_TOP,
        themeKey = "commerce.dialog.v1",
        windowProfile = PluginWindowProfile.TRANSLUCENT)
public final class DetailActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        X2C.resources(DetailActivity.class).setContentView(this, "detail");
    }
}
```

构建期解析业务 module 及其 plugin-private runtime 依赖闭包中的完整 Activity 继承链，只把直接连接 framework `Activity` 的链底
改写为宿主中间层，并同步改写必要 callsite；业务源码不需要继承专用插件基类：

```text
res XML/values/drawable
  -> X2C generated Java -> JavaCompile -> codegen.jar
  -> Activity superclass/final-API callsite transform
  -> activity-plugin.jar + activities.json
  -> D8 -> codegen-dex.jar
```

带 `@X2cPluginActivity` 的入口必须是 public concrete class，并具有 public 无参构造函数。入口可以直接
继承 `android.app.Activity`，也可以经过 module 自身的一层或多层纯 class 自定义基类；同 module 的中间
`BaseActivity` 不需要注解，也不会进入 registry 或占用 launchMode slot。例如：

```text
DemoActivity -> BaseActivity -> android.app.Activity
                        transform
DemoActivity -> BaseActivity -> PluginActivity
```

另一个安全入口是宿主实际持有、插件 `compileOnly` 的公共插件根：

```text
PluginDetailActivity -> dev.x2c.plugin.base.BasePluginActivity -> PluginActivity
```

此边界无需复制或改写公共 base，并由 parent-first ClassLoader 保持唯一类型身份。它不能作为 Manifest 原生
宿主 Activity 的父类；公共 base 已预编译，其内部也不能调用依赖 transform 的 final Activity API。

需要宿主和插件共享正常 `BaseActivity extends Activity` 源码时，在业务 project 的根上标记：

```java
@X2cPluginBase(include = {PluginPrivateDependency.class})
public abstract class BusinessBaseActivity extends Activity { /* ... */ }
```

插件使用 `compileOnly(project(":business-base"))`，宿主使用 `implementation`。构建器只复制被插件入口
真实继承的标注 base 链、nest/内部实现类、Java 8 `EnclosingMethod` 关联的匿名/局部类，以及 `include`
明确声明的插件私有闭包。普通 compileOnly 引用
不会复制进 payload；插件 ClassLoader 查找不到时会自动交给宿主 ClassLoader。仅宿主
BaseActivity、AppCompat/FragmentActivity/ComponentActivity 仍会在 Activity 继承闭包
无法闭合时构建失败。遗漏入口注解、`singleTask`/`singleInstance` 在单个 `windowProfile` 下超过 8 个、未知组件或不安全
final API 同样 fail closed。

final API 与 ContentResolver 的改写同时覆盖方法引用：`invokedynamic`（LambdaMetafactory，包括 Kotlin 函数引用）
的实现 `MethodHandle` 和 `ldc` 常量 `MethodHandle` 与直接调用走同一套判定，可桥接的改为静态 bridge
句柄，不安全的同样构建期失败。

marker 来自 `x2c-plugin-api`，业务 base project 对它使用 `compileOnly`，不会把 API 打入宿主或插件副本。

第一阶段依赖闭包接受传递 JAR、classes 目录和无资源 Android library classes。Android resources、Java
resources、assets、依赖自带的 JNI、重复 class、X2C 宿主包以及 AndroidX/AppCompat/Material 会在构建期拒绝
（插件模块自己的 so 通过 `jniLibs` 或 `x2c.nativeLibraryDirectories` 打包，见接入指南 2.7）。转换报告
记录每个插件私有依赖的 class 数量、canonical class SHA-256 和 compileOnly host-fallback 策略；
最终签名 payload digest 覆盖 module、依赖和 generated registry。

因此这里有两种不同的“共用 BaseActivity”语义：

| 方案 | 当前支持 | 运行时身份 |
|---|---|---|
| 多个插件继承宿主持有的 `BasePluginActivity` | 是 | 全进程唯一、parent-first，但它必须以 `PluginActivity` 为根 |
| 插件 `compileOnly` 标注的 `BusinessBaseActivity` | 是 | 选择性复制为 plugin-private 副本，链底改为 `PluginActivity` |
| 插件 `compileOnly` 继承未标注的宿主 `HostBaseActivity` | 否，构建期报错 | 未转换宿主 class 无法充当 delegate 根 |
| 宿主和插件复用同一 base library，各自编译/转换 | 是（第一阶段纯 class） | 同 FQCN、不同 ClassLoader/identity/static state |

Shadow 属于最后一种思路：它转换完整插件输入闭包中的 BaseActivity，不是直接继承宿主进程已经加载的原始
BaseActivity。Shadow 的插件基类代码和生命周期可以执行，是因为该基类副本本身也参与了 transform；这里的
`@X2cPluginBase + compileOnly project` 实现相同的 ClassLoader 结果，但复制范围被注解和依赖闭包约束。

## 模块职责

| Module | 归属 | 职责 |
|---|---|---|
| `x2c-plugin-api` | 宿主 + plugin/base project compileOnly | 四类组件 annotation、Base marker、launchMode、metadata/registry contract |
| `x2c-plugin-base` | 宿主 implementation + plugin compileOnly | 四类宿主持有的插件专用公共 delegate 根 |
| `x2c-plugin-loader` | 宿主 | descriptor、RSA 签名、SHA-256、防降级、私有只读安装、ClassLoader |
| `x2c-plugin-runtime` | 宿主 AAR | 四类组件中间层、真实代理容器、生命周期、Intent 路由，以及 `X2cRouter` 打开下发插件的实现 |
| `activity-compiler` | 构建机 | ASM 组件父类/callsite 转换、direct-constructor registry 生成 |
| `activity-gradle-plugin` | 构建机 | 把组件 transform 插入 `codegen.jar` 与 D8 之间；配置统一读取 `x2c {}` |
| `x2c-runtime` | 宿主 | X2C module/resource registry、图片 SPI、`X2cRouter`、plugin-first/host-fallback ClassLoader |

插件 payload 不得打入 `x2c-runtime`、`x2c-plugin-api/base/runtime/loader`。`PluginClassLoader` 对这些包和
Android/Java 平台包强制 parent-first，避免 singleton 与类型身份分裂；其余业务类 plugin-first，插件中
不存在时自然回退宿主。因此宿主业务能力不需要额外注解，但如果同名类也被显式打进插件，则插件副本优先。

插件宿主在真实 `Application.onCreate` 或加固 SDK 确认环境就绪后调用
`X2C.init(application, PluginHostConfig)`；它同时初始化基础 runtime 并一次性解析宿主拥有的
Activity 主题表。组件 runtime ABI 9 的 Application、主题、Window Profile 与代码身份契约见
[HOST_APPLICATION_CONTRACT](HOST_APPLICATION_CONTRACT.md)。插件安装器、generated `X2cModule`、Activity 和资源访问只验证宿主已经
初始化，不再重复绑定 Context/ClassLoader。每个插件 module 的 Provider/Layout registry 在首次 load 时
初始化一次，并缓存业务 anchor class 到 module 的映射；后续 `X2C.resources(Activity.class)` 不再执行
bootstrap 反射。

## Activity 创建与反射边界

每个独立 DEX JAR 都包含相同类名 `dev.x2c.generated.plugin.ComponentRegistry`，但它们位于不同
`PluginClassLoader`，所以可以并存。宿主安装时对这个固定类名执行一次 constructor reflection；registry
内部是 generated switch 和直接 `new DetailActivity()`，Activity 路由和逐实例创建均不使用反射。

因此准确承诺是“一次固定 registry bootstrap 反射，零逐 Activity 反射”，不是 JVM/ART 意义上的绝对
零反射。动态获得一个服务端 DEX 中事先未知的首个类型，本身必须存在类名查找或等价 VM 链接步骤。

## 代理池与 launchMode

宿主 Manifest 声明 128 个不可导出的真实 Activity，分为四组容器：`OPAQUE`、`TRANSLUCENT` 两种
Profile，各有“默认”和“声明 configChanges”两组，每组包含：

| launchMode | 容器数 |
|---|---:|
| `standard` | 8 |
| `singleTop` | 8 |
| `singleTask` | 8 |
| `singleInstance` | 8 |

配置变化：默认组容器不声明 `configChanges`，任何配置变化都由系统重建，与未声明的原生 Activity 一致。
`@X2cPluginActivity(configChanges = {...})` 的 Activity 分配到声明了全部 `PluginConfigChange` 的容器组：
容器用 `Configuration.diff` 计算变化项，全部在插件声明范围内时转发 `onConfigurationChanged`，页面不重建；
出现未声明的变化时调用 `recreate()`，与原生对未声明变化的处理一致（隐藏的窗口/资源位不参与判断）。
只提供 API 26 起可用的标志，避免较低 compileSdk 的宿主无法合并 Manifest；更新的配置项仍由系统重建。

slot 对 `pluginId/activityClass` 稳定分配，全进程每个 `Profile + launchMode` 共 8 个，由所有插件共用。
宿主发版时无法预知后续会下发多少页面，因此池满是正常状态，不会让启动失败：

- 先回收最久未使用、且本进程没有存活容器的 slot；
- `standard`/`singleTop` 的 slot 全部有存活容器时共享最久未使用的那个（每个实例按自身 Intent 决定承载哪个
  页面，投错的 `onNewIntent` 会被重定向），所以这两种模式的页面数量没有上限。
  共享期间，按组件匹配的 `FLAG_ACTIVITY_CLEAR_TOP` 可能清到同 slot 的其他页面，被回收 slot 的 `singleTop` 页面也可能
  新建实例而不是复用；依赖这些语义的页面应控制同时存活的数量；
- `singleTask`/`singleInstance` 不抢占存活容器：8 个都有存活实例时，新页面改用 `standard` 容器打开并上报
  `CONTAINER_POOL_EXHAUSTED`（失去单实例语义，但页面可用）。单个插件声明超过 8 个仍在构建期报错。

`standard` 的同一代理 class 仍可由 Android 建立多个实例；其他三种模式依靠不同代理
class 隔离系统 task 语义。当前不支持热卸载，升级必须进入新进程。

进程死亡与容器复用：

- 框架重建的容器（旋转、返回到进程死亡前的页面）会按自身 Intent 重新认领所在 slot，后续启动的其他插件
  Activity 不会再被分到这个仍存活的容器 class。
- `singleTask`/`singleInstance` 的容器可能在任务里休眠、跨进程死亡且不被重建，因此它们的 slot 归属持久化在
  宿主私有 SharedPreferences，容器真正 finish 时释放；应用不再有任何 task（如用户划掉最近任务）时启动即清空。
- 复用的容器若收到属于其他插件 Activity 的 `onNewIntent`，不会投递给当前 delegate，而是把 slot 固定给当前
  delegate 后，为目标重新分配容器并启动。
- 插件未安装、Activity 被升级删除或 Window profile 改变时，系统重建容器不再抛异常形成崩溃循环，而是记录
  `X2cPluginContainer` 错误日志后 `finish()`，用户回到宿主界面。插件加载以服务端配置为准：本次启动的配置
  返回前不加载（明确超时后按宿主约定的兜底策略处理），加载完成后由宿主界面重新路由，不需要在
  `Application.onCreate` 无条件同步安装。

Intent 与状态的 ClassLoader：插件 Intent extras、`onActivityResult` 的 data 在投递前绑定插件 ClassLoader；插件
`onSaveInstanceState` 写入独立的嵌套 Bundle（`dev.x2c.plugin.state.PLUGIN`），恢复时先绑定插件 ClassLoader 再交给
业务，因此插件自定义 `Parcelable` 和自定义 View `SavedState` 可以跨旋转和进程死亡恢复。旧版本保存的扁平状态仍可读取。

## 当前 Activity API

插件 delegate 继承 framework `Activity`，但从不被系统 attach。任何既没有被 `PluginActivity` 覆盖、也没有被
转换器重定向的 Activity 方法都会在空的 framework 状态上执行，结果是空指针或错误返回值。因此 Activity
API 由一张代理表统一管理（`x2c-gradle-plugin/activity-compiler/src/main/resources/dev/x2c/plugin/compiler/plugin-activity-api.txt`），
表外 API 一律在构建期失败：

| 类型 | 含义 | 插件能否重写 |
|---|---|---|
| `callback` | 容器把系统回调转发给 delegate；delegate 的根实现回到容器执行 framework 逻辑 | 可以，需要像普通 Activity 一样调用 `super` |
| `delegate` | `PluginActivity` 覆盖实现，作用在宿主容器上 | 可以；系统不会在 delegate 上调用它 |
| `redirect` | 转换器把调用点改写为在宿主容器上执行（每个类生成私有合成静态 helper） | 不可以 |
| `deny` | 语义上无法成立，构建期失败并给出替代方案 | 不可以 |

已转发回调（callback）：

- 生命周期与状态：`onCreate/start/restart/postCreate/resume/postResume/pause/stop/destroy`、`onNewIntent`、
  save/restore state、activity result、permission result、configuration/memory、content changed、window focus、
  user interaction/leave hint、`onBackPressed`、`finish()`（系统返回键触发的 finish 也会经过插件的 `finish()` 重写）；
- 输入与窗口：`dispatchTouchEvent`、`onTouchEvent`、`dispatchKeyEvent`、`onKeyDown/onKeyUp/onKeyLongPress`、
  `onAttachedToWindow/onDetachedFromWindow`；
- 多窗口/画中画/顶层：`onMultiWindowModeChanged`、`onPictureInPictureModeChanged`（两种重载）、
  `onTopResumedActivityChanged`；
- 菜单：`onCreateOptionsMenu/onPrepareOptionsMenu/onOptionsItemSelected/onOptionsMenuClosed`、
  `onCreateContextMenu/onContextItemSelected/onContextMenuClosed`。

容器执行（redirect）：`getOnBackInvokedDispatcher`（预测性返回）、`shouldShowRequestPermissionRationale`、
`hasWindowFocus`、`isInMultiWindowMode/isInPictureInPictureMode`、`isChangingConfigurations/getChangingConfigurations`、
`getCallingPackage/getReferrer`、`startIntentSender(ForResult)`（结果回到插件 `onActivityResult`）、
`createPendingResult`、`setShowWhenLocked/setTurnScreenOn/setInheritShowWhenLocked`、`setTaskDescription`、
`reportFullyDrawn`、`setVisible`、`getActionBar/setActionBar`、options/context menu 打开/关闭/失效与注册、
`overrideActivityTransition/clearOverrideActivityTransition/overridePendingTransition(III)`、postponed/shared-element
转场、画中画进入与参数、`startActionMode`、`takeKeyEvents`、immersive、lock task、截屏回调和
`setRecentsScreenshotEnabled`、`requestDragAndDropPermissions`。

返回键：targetSdk 36 的应用在 Android 16+ 设备上默认启用预测性返回，系统不再调用 `onBackPressed()`，
也不再分发 `KEYCODE_BACK`，原生 Activity 同样如此。页面内有可回退状态（详情、全屏、弹层）时，应在该状态
期间通过 `getOnBackInvokedDispatcher()` 注册 `OnBackInvokedCallback`（API 33+，已在代理表中重定向到容器），
退出该状态时注销；同时保留 `onBackPressed()` 兼容旧设备。退出动画写在 `finish()` 重写里，系统返回也会经过它。
fixture 的 `InternalBack` 是参考实现。

明确拒绝（deny）：`register/unregisterActivityLifecycleCallbacks`（改用 `X2C.registerActivityLifecycleCallbacks`）、
`getCallingActivity`（系统只知道容器类名）、`getParentActivityIntent/navigateUpTo/shouldUpRecreateTask/onNavigateUp`
（插件没有 Manifest parent）、`startActivityIfNeeded/startNextMatchingActivity`（绕过插件路由）、
`getFragmentManager/getLoaderManager`、`getLastNonConfigurationInstance/onRetainNonConfigurationInstance`。

判定规则：

- 静态类型是插件 Activity（含插件内 BaseActivity、`PluginActivity`、`BasePluginActivity`）或 `super` 调用：表外
  API 构建失败；
- 插件 Activity 重写了不在 `callback`/`delegate` 中的 Activity 方法：构建失败，因为该重写永远不会被调用；
- helper 中静态类型为 `android.app.Activity` 的调用无法在编译期区分插件与宿主 Activity：`redirect` 项照常
  改写，其他表外 API 改为运行期检查，接收者是插件 delegate 时上报 `UNSUPPORTED_ACTIVITY_API` 并改在宿主容器上执行，
  宿主 Activity 和 `X2C.frameworkActivity(activity)` 不受影响；
- 确实需要在宿主容器上执行的表外 API，显式写 `X2C.frameworkActivity(this).xxx(...)`；
- 把插件 Activity 传给 `ActivityOptions`、`KeyguardManager`、`NfcAdapter`、`CardEmulation` 时，转换器自动换成容器；
- 页面在 `attachBaseContext` 中传入的 `createConfigurationContext(...)`（如应用内切换语言）和
  `applyOverrideConfiguration` 对 `getResources()`/`getTheme()` 生效。

Activity API 全集来自 compileSdk 36 快照，并与构建时 compileSdk 的 `android.jar` 合并，所以业务使用更高
compileSdk 时新增的 Activity 方法也会受检。`:x2c-plugin-runtime:activityApiPolicyTest`（包含在 `check` 与
`scripts/verify.sh` 中）校验代理表与 `PluginActivity`/`PluginContainerActivity`/android.jar 一致；升级 runtime
的 compileSdk 后它会列出新增/删除的 API，审阅代理表后用 `-Px2c.updateActivityApi=true` 重新生成快照。

- 显式生命周期观察入口：`X2C.registerActivityLifecycleCallbacks(...)` / `unregisterActivityLifecycleCallbacks(...)`，普通 Activity 保持原对象，插件回调接收稳定业务 delegate；支持全局或定义加载器范围，API 29+ 包括 pre/post 回调。直接注册宿主 Application 的回调仍保持容器身份，具体边界见 [Application 契约](HOST_APPLICATION_CONTRACT.md#统一-activity-生命周期注册入口)。

fixture 组件矩阵实际覆盖：宿主→插件、同插件普通显式 `Intent`、插件→插件 Result、跨两个
`PluginClassLoader`、插件→宿主，以及 standard/singleTop/singleTask/singleInstance 与 `onNewIntent`。跨插件时使用
`X2cRouter.open(context, "x2c://<pluginId>/<route>")`（或 `PluginActivityManager.startActivity(...)` 明确给出目标
pluginId 与类名）；插件打开宿主页面使用宿主注册的 `x2c://host/<route>`；同插件显式 Intent 会由 delegate
自动识别并路由。`scripts/verify-plugin-showcases.sh` 可在连接设备上从冷启动自动执行完整链路。

Java 不能 override 的 final Activity API 由 transformer 改写到 receiver-aware 静态 bridge。bridge 运行时
仅把 `PluginActivity` 接收者切换到真实容器，外部真实 Activity 保持原调用；helper class 中以
`Activity` 声明的接收者也因此安全。`setFinishOnTouchOutside` 本身不是 final，由 `PluginActivity` 正常 override。
已知无法保持语义的 deprecated managed-dialog/keyboard/splash 等 final
API 会构建失败。FragmentManager/LoaderManager、voice interaction、Activity embedding 以及代理表之外的
Window callback 不属于支持范围，使用时构建失败。

当前实现是轻量、受限的 Activity ABI，不等价于完整 Shadow。Shadow 的稳定性来自把插件字节码中的
`Activity` 类型整体替换为不继承 framework Activity 的代理类型，并按目标 Android SDK 自动生成容器、
delegate 和 API 转发表；它不是复制 framework Activity 字段。面向多个长期演进的真实项目，下一阶段应采用
这种“android.jar 驱动的代理代码生成 + ABI 差异审计”设计。直接引入完整 Shadow 仅在需要其 APK 资源、
AndroidX/Fragment 与完整组件生态时更合适；本项目的 class-only JAR 仍可保留自己的加载器与 X2C 资源层。

Activity 构造函数/字段初始化阶段不得访问 Context、Window 或 Resources；delegate 在构造完成后才 attach
真实容器。attach 会在 runtime 状态注入完成后通过虚调用进入业务/BaseActivity 的
`attachBaseContext`，并要求最终调用 `super`。生命周期由容器转发给业务对象，业务继承链最终调用
`PluginActivity.onXxx` 时再回桥真实容器的 `Activity.super.onXxx`，因此 `super` 的时点和普通 Android
一致。推荐所有 Android 初始化放入 `onCreate`。

## 服务端 DEX 安装协议

服务端返回三个对象：`payload.dex.jar`、固定七行 UTF-8 descriptor、RSA signature。descriptor 是：

```text
x2c-plugin-v2
<pluginId>
<positive versionCode>
<versionName>
<positive component runtime ABI version>
<lowercase sha256 of canonical packaged dependency classes>
<lowercase sha256 of payload>
```

签名算法当前为 `SHA256withRSA`，签名输入是 descriptor 的原始 canonical bytes。宿主固定 publisher public
key，先验签 metadata，并在落盘前校验 host/plugin component runtime ABI。descriptor 不维护宿主业务 API
白名单；宿主依赖按正常 ClassLoader 链在首次使用时解析。dependency closure digest 用于服务端目录和构建
报告审计，最终 payload digest 同时绑定 module、依赖、transform 和 registry。通过后再把
payload 流式写入 app 私有目录并校验 SHA-256。动态代码临时文件会在写入任何
内容前设为只读，以满足 Android 14 动态代码加载要求；安装器持久化每个 pluginId 的最高 versionCode，
拒绝降级及“相同 versionCode、不同摘要”。灰度、停用和回滚由服务端配置完成：回滚时把已知可用的内容用
更高的 versionCode 重新签名下发，客户端不做本地崩溃回滚，也不能为回滚放宽防降级检查。下载超时、断点续传、
磁盘配额和旧版本清理由 `X2cPluginManager` 提供，见 [PLUGIN_DELIVERY](PLUGIN_DELIVERY.md)。

fixture 内的 private key 只用于可重复测试，不能复制到生产；生产私钥必须留在隔离签名服务/HSM。

## Google Play 风险

如果可执行 DEX/JAR 由自有服务端在安装后下发，这不是一个可以承诺通过 Google Play 审核的方案。Google
Play 的 Device and Network Abuse 政策通常禁止应用从 Google Play 之外下载可执行代码并用于自我更新；
即使代码具备 RSA 签名、只修改 UI、没有 native code，也不会自动获得豁免；载荷携带 so 时同样适用。技术安全校验解决的是供应链
完整性，不解决商店合规性。

面向 Google Play 的发行版应关闭服务端 DEX，改用 Play Feature Delivery 或随 APK/AAB 发布的代码；服务端
只下发数据、配置和图片。若业务必须后发 DEX，应按目标地区和分发渠道单独评估，通常需要非 Play 渠道，
不能把 Play Asset Delivery 视为任意远程代码更新通道。

参考：

- [Google Play Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/9888379)
- [Android dynamic code loading risks](https://developer.android.com/privacy-and-security/risks/dynamic-code-loading)
- [Play Feature Delivery](https://developer.android.com/guide/playcore/feature-delivery)

## 已有验证

- ASM 自测：三层 BaseActivity 继承链只改最底 framework 锚点、标注 compileOnly base/helper/include 精确闭包、
  Java 8 匿名类结构闭包、`setFinishOnTouchOutside` 虚分派 override、final API receiver-aware bridge、
  非 Activity 标注根和未标注外部基类拒绝、基类 final API bridge、
  direct Activity 与 lifecycle super call、跨 helper final API callsite、annotation/launchMode、direct registry、
  deterministic JAR、遗漏 annotation、无法桥接的 final API 和 8-slot 上限 fail-closed；
- runtime 单测：两种 Profile × 四种 mode 独立分配、同 key 稳定、池满时 LRU 回收/共享/降级、uninstall 回收；
- loader 自测：descriptor round-trip、RSA 验签、metadata 篡改拒绝；
- fixture：两个物理 DEX JAR、两个 ClassLoader、两个 registry、Layout/资源/图片页和四大组件页、128 个 Manifest Activity 容器；
- ADB 导航测试：宿主/同插件/跨插件/宿主回跳、plugin Activity Result、四种 launchMode/new-intent；Layout 页
  同时验证公共插件 base 与业务类由不同 ClassLoader 持有；
- `scripts/verify.sh`：JAR/DEX/Manifest/签名 envelope/宿主隔离/确定性检查；
- `scripts/verify-agp-compatibility.sh`：Activity Gradle 插件与原资源插件共用 AGP 3.5.x–8.x 代表版本矩阵，
  并验证 JDK 8/11/17 下 D8 自动选择与 Android Studio generated-source model。
