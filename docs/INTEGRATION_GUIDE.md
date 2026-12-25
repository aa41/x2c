# X2C 业务接入指南

面向业务团队的分角色接入手册。架构与原理见 [ARCHITECTURE](ARCHITECTURE.md)；用 AI 助手接入时直接使用
[AI 接入提示词](AI_PROMPTS.md)。

> 适用版本：组件 runtime ABI 9，AGP 3.5.x–8.x（暂不支持 AGP 9），minSdk 21。

## 0. 先判断：能不能接、用哪种模式

| 你的需求 | 选择 |
|---|---|
| 页面/功能需要在宿主 APK 发版之后由服务端下发 | **插件模式**（`pluginMode=true`，产物是只含代码的 DEX JAR） |
| 只是普通 Android 库，随宿主一起打包 | **普通模式**（`pluginMode=false`，产物是标准 AAR，见 [PLUGIN_MODE](PLUGIN_MODE.md)） |
| 发行渠道是 Google Play | 不要启用服务端下发 DEX（政策风险，见 [ACTIVITY_PLUGIN](ACTIVITY_PLUGIN.md#google-play-风险)） |

插件模式当前**不支持**，遇到这些先改设计或留在宿主：

- AndroidX / AppCompat / Fragment / Material 作为插件 Activity 的父类或依赖；
- 插件自带 Activity 主题、自定义属性（`declare-styleable`、`?attr/...`）、vector/9-patch/动画 drawable、
  locale/night/density 等 qualifier（View 上的 `style=`、`?android:attr/...` 和 `<ripple>` 已支持，见 2.3）；
- 插件 Manifest 中声明组件、权限或被系统冷启动的 intent-filter；
- 热更新替换已加载的插件（新版本在下次冷启动生效）；
- assets、Java resources，以及依赖 AAR 自带的 so（插件模块自己的 so 已支持，见 2.7）。

不支持的输入一律**构建失败**并给出原因，不会生成“能编过但运行错”的产物。构建期无法发现的限制
（多进程、库脱糖等）以及插件页面的使用规范（不直接调用三方 SDK、不作为冷启动入口）集中列在 [第 6 章](#6-已知限制与坑点)，接入前务必通读。

## 1. 角色与流程

```text
插件开发 ──► 构建 x2cBuildRelease ──► 发布运维：签名 + 上传 CDN + 写配置
                                                     │
宿主接入：初始化 SDK ◄── 业务配置接口（宿主自己请求、解析）◄┘
          └─► X2cPluginManager.applyConfig ──► load ──► 打开插件页面
```

| 角色 | 负责 | 产出 |
|---|---|---|
| 插件开发 | 插件模块、页面、资源 | `codegen-dex.jar` + `activities.json` |
| 宿主接入 | SDK 初始化、配置对接、入口、主题、图片、混淆 | 能按配置加载插件的宿主 APK |
| 发布运维 | 签名密钥、发布流水线、版本区间、回滚、监控 | 服务端配置条目 + CDN 文件 |

---

## 2. 插件开发

### 2.1 模块配置

```kotlin
plugins {
    id("com.android.library")
    id("dev.x2c.codegen") version "<x2c 版本>"
    id("dev.x2c.activity-plugin") version "<x2c 版本>"   // 含 Activity/Service 等组件时
}

dependencies {
    // 宿主持有的运行时一律 compileOnly，不能打进插件
    compileOnly("dev.x2c:x2c-runtime:<x2c 版本>")
    compileOnly("dev.x2c:x2c-plugin-runtime:<x2c 版本>")
    compileOnly("dev.x2c:x2c-plugin-base:<x2c 版本>")
    compileOnly("dev.x2c:x2c-plugin-api:<x2c 版本>")
    // 可选：共享业务 BaseActivity 所在的工程（见 2.2）
    compileOnly(project(":business-base"))
}

x2c {
    pluginMode.set(true)
    pluginId.set("com.example.checkout")                 // 全局唯一、长期稳定
    generatedPackage.set("com.example.checkout.generated") // 同时加载的插件间唯一
    minApi.set(21)
    // 有位图时：assetLockFile.set(layout.projectDirectory.file("x2c-assets.lock.json"))
    // 有自定义 View 时：customViewsFile.set(layout.projectDirectory.file("x2c-custom-views.json"))
}
```

插件 Manifest 保持为空（不声明 Activity/Service/Receiver/Provider/主题）。

### 2.2 声明组件

```java
@X2cPluginActivity(
        launchMode = PluginLaunchMode.STANDARD,          // STANDARD / SINGLE_TOP / SINGLE_TASK / SINGLE_INSTANCE
        themeKey = "checkout.light.v1",                  // 宿主主题表中的 key，可省略用默认主题
        windowProfile = PluginWindowProfile.OPAQUE)      // OPAQUE（默认）或 TRANSLUCENT
public final class CheckoutActivity extends BusinessBaseActivity { ... }

// 路由：route 在插件内唯一，entry 标记插件默认页（x2c://<pluginId> 打开它），见 3.4
@X2cPluginActivity(route = "/order/detail")
public final class OrderDetailActivity extends BusinessBaseActivity { ... }

// 视频、WebView、游戏等不希望旋转时重建的页面，像原生 android:configChanges 一样声明：
@X2cPluginActivity(configChanges = {
        PluginConfigChange.ORIENTATION, PluginConfigChange.SCREEN_SIZE,
        PluginConfigChange.SMALLEST_SCREEN_SIZE, PluginConfigChange.SCREEN_LAYOUT})
public final class PlayerActivity extends BusinessBaseActivity {
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 页面不重建：在这里按新方向调整布局，播放、WebView 等状态保持不变
    }
}

@X2cPluginService public final class SyncService extends Service { ... }
@X2cPluginReceiver public final class RefreshReceiver extends BroadcastReceiver { ... }
@X2cPluginProvider(authority = "com.example.checkout.data")
public final class CheckoutProvider extends ContentProvider { ... }
```

- 入口类必须是 `public`、非抽象，且有 public 无参构造；同一插件内的中间父类不需要注解。
- 宿主和插件共用的业务 BaseActivity：在 base 工程给根类加 `@X2cPluginBase`，插件以 `compileOnly`
  依赖该工程，构建时只复制被继承的那条父类链。未加注解的宿主 BaseActivity 不能当插件父类。
- `configChanges`：声明的配置变化回调 `onConfigurationChanged`，页面不重建；未声明的变化仍然重建，
  与原生语义一致。可选值与 `android:configChanges` 对应（API 26 起的标志）。不声明时与原生默认行为相同：
  任何配置变化都会重建页面，状态需写进 `onSaveInstanceState`。
- 容量：`standard`/`singleTop` 页面数量不限；`singleTask`/`singleInstance` 每种 `windowProfile` 下单插件最多
  8 个，声明了 `configChanges` 的 Activity 单独计数。Service 全进程同时使用最多 8 个。

### 2.3 资源与布局

插件代码**不要使用 `R`**，统一通过 `X2cResources`：

```java
X2cResources res = X2C.resources(CheckoutActivity.class);
res.setContentView(this, "activity_checkout");
TextView title = res.requireView(getWindow().getDecorView(), "title", TextView.class);
title.setText(res.string("order_title", orderNo));
int color = res.color("brand_primary");
String items = res.getQuantityString("cart_items", count, count); // 与 Resources 相同：count 选择复数形式
res.loadImage(bannerView, "checkout_banner");            // 插件位图走 CDN + 宿主图片加载器
Drawable icon = res.getDrawable(this, "host_only_icon"); // 插件未声明时回退宿主资源
```

- 插件自己声明的资源优先；插件没有的 string/color/bool/integer/dimen/drawable 回退宿主同名资源。
- **View 样式**：布局中的 `style="@style/Name"` 和 `android:textAppearance="@style/Name"` 在构建期展开为
  属性，优先级与 Android 一致（显式属性 > style 链 > textAppearance）。style 只能设置 `android:` 属性，
  父样式只能是插件自己的 style（显式 `parent` 或点号隐式父样式）；继承 `@android:style/`、AppCompat、
  Material 或宿主 style 会构建失败。
- **系统主题属性**：属性值可写 `?android:attr/xxx`（如 `?android:attr/textColorPrimary`、
  `?android:attr/selectableItemBackground`、`?android:attr/listPreferredItemHeight`），运行时按页面主题
  （宿主 `themeKey` 对应的 style）解析；主题未定义该属性时使用系统浅色主题的值并上报 `THEME_ATTRIBUTE_MISSING`。自定义 `?attr/xxx` 仍不支持。
- **水波纹**：`<ripple>` drawable 支持 `android:color`（颜色、`@color/` 或 `?android:attr/`）、
  `android:radius`、内容 `<item>` 和一个 `@android:id/mask` item。
- `R2.id` 只能当 View ID 用，不能传给系统 `Resources.getXxx()`。
- 布局里引用而插件未定义的宿主资源会被自动推断，记录在 `report.json` 的 `inferredHostResources`，
  宿主缺失时插件加载阶段就会失败。
- **资源名在打包时检查**：代码里写死的名字（常量、局部变量、三元表达式都能识别）在生成 `codegen.jar` 时逐个核对。
  - 控件 id、布局、复数和 CDN 图片只能来自插件，不存在就**构建失败**，并给出最接近的名字；
  - 其他类型可以来自宿主。配置每个目标宿主版本的 `R.txt` 后，名字必须在**每一份**里都存在，布局 XML 引用的宿主资源
    也一起核对；不配置则只警告“未验证”，并单独提示疑似拼写错误的名字：

    ```kotlin
    x2c {
        // 宿主工程 build/intermediates/runtime_symbol_list/<variant>/.../R.txt，每个宿主版本归档一份
        hostResourceFiles.from("host-symbols/host-120.txt", "host-symbols/host-121.txt")
        ignoredResourceNames.add("id/legacy_view")   // 确认无误的例外
    }
    ```
  - 先用 `hasResource`/`findIdentifier` 判断过的名字视为可选，不检查；
  - 运行时拼接的名字（如 `"cover_" + index`）无法检查，只统计数量；把句柄传给工具方法时，按插件自己的句柄检查；
  - 结果在 `build/reports/x2c/<variant>/resource-references.json`，其中 `hostResources` 就是宿主需要提供的资源清单。

### 2.4 编写插件 Activity 的规则

插件 Activity 实际运行在宿主的容器 Activity 里，Activity API 由一张代理表管理，表外 API **构建失败**：

- **可以照常重写并调用 `super`**：生命周期、`onActivityResult`、权限回调、`onConfigurationChanged`
  （配置变化：未在注解中声明 `configChanges` 时页面会重建；声明后才回调，见 2.2）、
  `onBackPressed`、`finish()`、触摸/按键（`dispatchTouchEvent`、`onKeyDown/Up` 等）、
  `onAttachedToWindow`、多窗口/画中画变化、options/context menu 回调。
- **可以直接调用**（在宿主容器上执行）：`getOnBackInvokedDispatcher`、
  `shouldShowRequestPermissionRationale`、`startIntentSenderForResult`、`setShowWhenLocked`、
  `isInMultiWindowMode`、`reportFullyDrawn`、`overrideActivityTransition`、ActionBar、菜单等。
- **不支持**：`registerActivityLifecycleCallbacks`（改用 `X2C.registerActivityLifecycleCallbacks`）、
  `getCallingActivity`、基于 Manifest parent 的向上导航、`startActivityIfNeeded`、framework
  Fragment/Loader、`getLastNonConfigurationInstance`。
- **插件页面禁止直接调用三方 SDK**（统计、支付、登录、分享、推送、广告等）。需要的能力由宿主封装成
  接口类（插件以 `compileOnly` 调用），SDK 的初始化、Activity 传递和生命周期都在宿主实现内部处理。
  三方 SDK 普遍依赖真实 Activity 身份、Manifest 声明或 AndroidX，插件页面无法保证这些前提。
- 确实需要系统真实 Activity 时（宿主封装的 SDK、代理表外的 API），写 `X2C.frameworkActivity(this)`：插件页面返回
  宿主容器，普通 Activity 原样返回，同一份源码在插件和 AAR 两种模式下都能编译和运行。
- `onNewIntent` 与原生一致，不会自动替换 `getIntent()`；需要时自己调用 `setIntent(intent)`。
- 组件类不能声明与 runtime 基类 final 方法同签名的非 private 方法（如 `getPluginId()`），构建时会要求改名。
- **返回键（重要）**：targetSdk 36 的应用在 Android 16+ 上不再收到 `onBackPressed()`。页面内有可回退
  状态（详情、全屏、弹层）时，在该状态期间通过 `getOnBackInvokedDispatcher()` 注册
  `OnBackInvokedCallback`，退出状态时注销，同时保留 `onBackPressed()` 兼容旧系统。参考 fixture 中的
  `InternalBack`。
- 退出动画写在 `finish()` 重写里，系统返回也会经过它。
- 构造函数和字段初始化中不要访问 Context/Window/Resources，放到 `onCreate`。
- 插件类实现**宿主**接口时，必须显式实现该接口的全部 default 方法；不要为带 default 方法的宿主接口写
  lambda/方法引用，也不要调用宿主接口的 static 方法或 `宿主接口.super.xxx()`。宿主与插件分别做 Java 8
  脱糖，宿主 minSdk < 24 时这些写法在任何系统版本上都会运行期报错，因此构建期会直接拦截。
- 跨插件或回宿主用 `X2cRouter.open(this, "x2c://目标pluginId/路由")` / `"x2c://host/路由"`（见 3.4）；同插件内普通
  显式 Intent 即可。

完整列表见 [ACTIVITY_PLUGIN](ACTIVITY_PLUGIN.md#当前-activity-api)。

### 2.5 构建与自检

```bash
./gradlew :checkout:x2cBuildRelease -Px2c.pluginMode=true -Px2c.enable=true
```

产物：`build/outputs/x2c/release/codegen-dex.jar`；报告：`build/reports/x2c/release/report.json`、
`activities.json`。安装了 AI Skill 时可再运行其 `postcheck.py` 做结构检查。

### 2.6 插件开发检查清单

- [ ] `pluginId`、`generatedPackage` 唯一且稳定；插件 Manifest 为空
- [ ] X2C 运行时全部 `compileOnly`；无 AndroidX/AppCompat/Material 依赖
- [ ] 业务代码无 `R.`、`TypedArray`、`getIdentifier`，全部走 `X2cResources`
- [ ] 入口组件均有注解；`themeKey` 已告知宿主
- [ ] 页面内返回逻辑已适配 Android 16（`OnBackInvokedCallback`）
- [ ] 插件代码不直接调用三方 SDK，统一经宿主封装的接口
- [ ] `x2cBuildRelease` 通过，`activities.json` 中组件、ABI、themeKey、windowProfile 正确
- [ ] 把 `inferredHostResources` 和插件调用的宿主类清单交给宿主（用于资源保留和混淆 keep）
- [ ] 有 so 时：`native-libs.json` 中 ABI 覆盖目标宿主的进程 ABI，`System.loadLibrary` 只在用到时调用

### 2.7 Native so（JNI）

插件可以自带 so，随 DEX 一起打进 `codegen-dex.jar` 的 `lib/<abi>/`，由同一份签名和 SHA-256 保护。
宿主安装时把**当前进程 ABI** 的 so 解压到插件版本目录（只读），插件代码照常调用：

```java
final class Codec {
    static { System.loadLibrary("codec"); }   // 必须由插件自己的类调用
    static native int decode(byte[] input);
}
```

so 的来源（构建时自动收集）：

- 插件模块的 `src/<sourceSet>/jniLibs/<abi>/lib*.so`；
- `x2c.nativeLibraryDirectories.from(...)` 指定的目录（布局同样是 `<abi>/lib*.so`，例如 CMake 产物）。

构建期校验，不满足即失败：

| 规则 | 原因 |
|---|---|
| ABI 目录只能是 `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`、`riscv64`，且 ELF 架构与目录一致 | 装得上但加载不了的 so 不允许进入载荷 |
| 64 位 so 的 `PT_LOAD` 必须按 16 KB 对齐（NDK r28+ 默认满足） | 否则在 16 KB 页设备（Android 15+）上加载失败；确需放行时 `x2c.requireNative16KbAlignment.set(false)` |
| `DT_NEEDED` 只能是同一 ABI 下一起打包的 so，或 NDK 公开系统库（`libc`、`liblog`、`libandroid` 等） | 插件 so 位于插件 ClassLoader 自己的链接命名空间，看不到宿主 APK 里的 so |
| 类里声明了 `native` 方法但载荷没有任何 so | 这种方法永远无法绑定 |
| 依赖 AAR 自带 `jni/` | 暂不支持；把 so 放进插件模块的 `jniLibs` |

使用约束：

- **进程 ABI 决定加载哪一份。** 宿主 APK 只带 32 位 so 时，64 位手机上进程也是 32 位，插件必须带
  `armeabi-v7a`。没有可用 ABI 时安装失败（`NATIVE_ABI_UNSUPPORTED`），不会装上再崩。
- **按需加载。** native 崩溃会直接杀掉宿主进程，Java 层捕获不到。不要在插件入口类或 `Application`
  阶段加载 so，只在真正用到的页面加载。
- **不依赖宿主 so，也不要与宿主重名。** 需要 `libc++_shared.so` 时插件自带一份。
- **不热替换。** 与 DEX 一致，新版本 so 在下次冷启动生效。
- `System.loadLibrary` 只在插件的 so 目录和系统库中查找；宿主里的 ReLinker、SoLoader 等封装找不到
  插件 so。

报告：`build/reports/x2c/release/native-libs.json` 列出每个 so 的 ABI、大小、SHA-256、对齐和依赖。

---

## 3. 宿主接入

### 3.1 依赖

```kotlin
dependencies {
    implementation("dev.x2c:x2c-runtime:<x2c 版本>")
    implementation("dev.x2c:x2c-plugin-loader:<x2c 版本>")
    implementation("dev.x2c:x2c-plugin-runtime:<x2c 版本>")
    implementation("dev.x2c:x2c-plugin-base:<x2c 版本>")
    implementation(project(":business-base"))   // 若插件使用共享 BaseActivity
}
```

整个应用中这几个模块只能各有一份。`x2c-plugin-runtime` 自带 128 个容器 Activity 和 consumer
混淆规则，无需手写 Manifest。只集成普通 AAR、不加载下发插件的宿主只需要 `x2c-runtime`，路由同样可用。

### 3.2 Application 初始化

```java
@Override public void onCreate() {
    super.onCreate();
    // 1. X2C 与插件 Activity 主题表（加固/壳 SDK 场景放在其就绪之后）
    //    最简写法是 X2C.init(this)：未声明 themeKey 的页面使用 SDK 自带的浅色无标题栏主题
    X2C.init(this, PluginHostConfig.builder()
            .defaultActivityTheme(R.style.HostPluginDefault)
            .activityTheme("checkout.light.v1", R.style.HostPluginCheckout)
            .build());
    // 2. 图片加载：桥接宿主的 Glide/Coil 等
    X2cImages.setLoader(new HostX2cImageLoader());
    // 3. 监控：转发到宿主的上报通道
    X2cMonitor.addListener(event -> HostTracker.track(event));
    X2cMonitor.setAttributeProvider(() -> HostTracker.commonFields());
    // 4. 插件管理器（只初始化，不加载任何插件）
    X2cPluginManager.initialize(this, PluginRepository.Config
            .builder(PluginSignatureVerifier.publicKey(PublisherKeys.CURRENT),   // PEM 或 Base64 文本
                    X2cPluginManager.hostVersionCode(this))
            // .downloader(new OkHttpPluginDownloader(client))  // 可选：复用宿主网络栈
            .build());
}
```

- 主题：插件 Activity 的 `themeKey` 映射到宿主真实 style；style 的窗口结构必须与 `windowProfile`
  一致（不透明/半透明、无 ActionBar），不一致时启动前就会失败。也可继承
  `@style/X2cPluginContainer.Opaque` 或 `.Translucent`。
- 图片：实现 `ImageLoader.load(ImageView, ImageAsset[, ImageLoadListener])`，返回可取消的
  `ImageRequest`。`ImageAsset` 带 HTTPS 地址、SHA-256、MIME 和字节数，宿主负责校验与缓存。
- 公钥：`PublisherKeys.CURRENT` 是发布方公钥（见 4.1），只放公钥。

### 3.3 对接配置接口

SDK 不调用配置接口。宿主按自己的协议请求，把每个插件条目转成 `PluginSpec`。推荐服务端直接返回
签名脚本生成的 `config-entry.json` 结构（见 4.2）：

```java
void onPluginConfig(JSONArray plugins) {   // 任意线程
    X2cPluginManager.get().applyConfig(
            PluginSpec.fromJson(plugins), result -> refreshPluginEntrances());
}

void onPluginConfigTimeout() {          // 仅在请求明确超时后
    X2cPluginManager.get().applyTimeoutFallback();
    refreshPluginEntrances();
}
```

- 配置返回前不会加载任何插件；超时兜底只复用服务端为**当前宿主版本**确认过的插件，宿主升级后失效。
- `PluginSpec.fromJson` 逐条解析：某一条损坏时上报 `CONFIG_INVALID` 并跳过，不影响其他插件；传入 null（没有可用应答）
  不改变任何状态，空数组表示停用全部插件。自定义协议用 `PluginSpec.builder(...)`。
- 回调结果中每个插件为 `READY`（可加载）、`PENDING_RESTART`（新版本已下载，下次冷启动生效）或
  `FAILED`（看 `error.errorCode`）。

### 3.4 打开页面：X2cRouter

插件页面通过路由打开，宿主不需要知道插件的类名。插件侧在注解中声明（见 2.2）：

```java
@X2cPluginActivity(route = "/home", entry = true)       // entry：插件默认页
public final class CheckoutHomeActivity extends BusinessBaseActivity { ... }

@X2cPluginActivity(route = "/order/detail")
public final class OrderDetailActivity extends BusinessBaseActivity { ... }
```

宿主（或其他插件）打开：

```java
X2cRouter.open(context, "x2c://com.example.checkout");                       // 默认页
X2cRouter.open(context, "x2c://com.example.checkout/order/detail?orderId=42");

X2cRouter.open(context, "x2c://com.example.checkout/order/detail", X2cRouter.Options.builder()
        .extras(extras)                 // 额外参数，与 URI 查询参数同名时以它为准
        .waitForReadyMs(3000)           // 可选：插件尚未就绪时最多等待配置结果 3 秒
        .forResult(REQUEST_ORDER)       // 可选：context 需为 Activity
        .callback(new X2cRouter.Callback() {
            @Override public void onOpened(X2cRouter.Request request) { }
            @Override public void onFailed(X2cRouter.Request request, String errorCode, Throwable error) {
                showUnavailable();      // NOT_CONFIGURED / ROUTE_NOT_FOUND / LOAD_FAILED ...
            }
        })
        .build());
```

- 打开流程：解析 URI → 拦截器 → （可选）等待配置结果 → 必要时 `load()` → 查找路由 → 启动页面。
  所有结果在主线程回调，并上报 `x2c.router.open` 事件。可在任意线程调用。
- 查询参数以 String 写入 Intent extras（`getStringExtra`）；需要其他类型时用 `Options.extras`。
- 默认不等待：插件未就绪时立即回调 `NOT_CONFIGURED`。设置 `waitForReadyMs` 后，配置返回且插件可加载
  则继续打开，超时回调 `ROUTE_WAIT_TIMEOUT`，配置已返回但不包含该插件回调 `NOT_CONFIGURED`。
- **宿主路由**：宿主注册后，插件用路由打开宿主页面，无需知道宿主类名：

  ```java
  X2cRouter.registerHostRoute("/login", LoginActivity.class);   // Application.onCreate
  X2cRouter.open(pluginActivity, "x2c://host/login");           // 插件内
  ```
- **随包模块**：以普通 AAR 集成的模块由宿主登记页面后，使用与插件相同的 URI，调用方不用随模式修改：

  ```java
  X2cRouter.registerBundledRoute("com.example.checkout", "", CheckoutHomeActivity.class);   // 默认页
  X2cRouter.registerBundledRoute("com.example.checkout", "/order/detail", OrderDetailActivity.class);
  ```

  登记过的 pluginId 归宿主 APK 所有，路由不会再为它加载下发的插件。
- **入口显隐**：`X2cRouter.canOpen(uri)` 判断当前能否打开（宿主页、随包页、已加载插件的页面，以及已配置但未加载的
  插件），不触发加载。
- **拦截器**：`X2cRouter.addInterceptor((context, request) -> ...)` 按注册顺序执行，返回 `true` 表示已
  处理（如跳转登录、降级到 H5/宿主页），路由随之结束并回调 `ROUTE_INTERCEPTED`；拦截器也可向
  `request.extras` 追加参数。
- 错误码：`ROUTE_INVALID`（URI 格式错误）、`ROUTE_NOT_FOUND`、`NOT_CONFIGURED`、`ROUTE_WAIT_TIMEOUT`、
  `ROUTE_INTERCEPTED`、`ROUTE_LAUNCH_FAILED`，以及加载阶段的 `LOAD_FAILED`、`INSTALLED_PAYLOAD_INVALID` 等。
- `PluginActivityManager.startActivity(context, pluginId, 类名)` 仍可用，适合已加载插件内部的精确跳转。

系统从最近任务恢复插件页面而插件尚未加载时，容器会自动关闭并上报，用户回到宿主界面。

### 3.5 混淆与资源保留

宿主 R8/资源压缩看不到后发插件的调用，需要：

- 为插件直接调用的宿主类和成员加 keep，例如 `-keep class com.example.host.api.** { *; }`；
  插件用到的三方库（kotlin-stdlib、Gson 等）也要保留；
- 插件布局推断出的宿主资源（`inferredHostResources`）和仅按名称访问的主题 style 加 `tools:keep`
  或静态引用；
- 使用了 coreLibraryDesugaring 的宿主，插件不要调用 `java.time` 等需要脱糖的 API（插件 D8 不做库脱糖）。

### 3.6 宿主检查清单

- [ ] 五个宿主模块各只有一份；`X2C.init` 只在真实 Application 调用一次
- [ ] 主题表覆盖所有插件 `themeKey`，窗口结构与 `windowProfile` 一致
- [ ] 已设置 `X2cImages` 加载器和 `X2cMonitor` 监听器
- [ ] 配置返回前插件入口不可用；超时只调用 `applyTimeoutFallback()`
- [ ] 插件入口统一用 `X2cRouter.open`，`onFailed` 有兜底；插件需要的宿主页面已 `registerHostRoute`
- [ ] 插件依赖的宿主 API、三方库、资源和 style 已 keep；release 包（开混淆）实测过
- [ ] 冷启动、覆盖安装升级、杀进程后从最近任务恢复三条路径实测过

---

## 4. 发布运维

### 4.1 签名密钥（一次性）

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out publisher.pem   # 私钥：放 CI 密钥库/HSM
openssl rsa -in publisher.pem -pubout -outform DER | base64                       # 公钥：写入宿主 PublisherKeys
```

宿主中用 `KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.decode(公钥)))`
得到 `PublicKey`，或直接使用 `PluginSignatureVerifier.publicKey(文本)`。私钥不得进入代码仓库或 APK。

### 4.2 每次发布

```bash
./gradlew :checkout:x2cBuildRelease -Px2c.pluginMode=true -Px2c.enable=true
scripts/sign-plugin-payload.sh \
    --module-dir checkout --variant release \
    --version-code 12 --version-name 1.4.0 \
    --private-key "$X2C_PUBLISHER_KEY" \
    --payload-url "https://cdn.example.com/x2c/checkout/<sha256>.jar" \
    --entry-class com.example.checkout.CheckoutEntry
```

输出 `payload.dex.jar`（上传到 `payloadUrl`）和 `config-entry.json`（含 base64 的描述文件与签名，
由配置接口下发给对应宿主版本）。建议 CDN 地址包含 SHA-256，文件永不覆盖。

不在本仓库内的流水线可以直接用 openssl 生成同样的结果：描述文件为 7 行 UTF-8（每行以 `\n` 结尾）：

```text
x2c-plugin-v2
<pluginId>
<versionCode>
<versionName>
<runtimeAbiVersion，来自 activities.json>
<dependencyClosureSha256，来自 activities.json>
<codegen-dex.jar 的 SHA-256 小写十六进制>
```

签名：`openssl dgst -sha256 -sign publisher.pem -out signature descriptor`（SHA256withRSA）。

### 4.3 版本规则

| 场景 | 做法 |
|---|---|
| 正常升级 | `versionCode` 严格递增；新版本在用户下次冷启动生效 |
| 回滚 | 把已知可用的包用**更高的 versionCode** 重新签名下发；客户端拒绝降级 |
| 停用 | 从该宿主版本的配置中移除插件 |
| 宿主兼容 | 服务端按宿主 versionCode 下发允许的插件版本区间 |
| 宿主 ABI 变化 | 插件 `runtimeAbiVersion` 必须与宿主一致；升级 X2C 后插件需重新构建 |

同一个 `versionCode` 永远不能对应不同的包内容，否则客户端以 `VERSION_REUSED` 拒绝。

### 4.4 监控与告警

按 `pluginId + versionCode + errorCode` 聚合 `X2cMonitor` 上报，建议告警：

- `x2c.plugin.load` 失败率、`x2c.plugin.download` 失败率与耗时分位；
- `SIGNATURE_INVALID`、`DIGEST_MISMATCH`、`VERSION_REUSED`（发布事故或链路被篡改）；
- `DISK_QUOTA`/`DISK_SPACE`、`x2c.plugin.container.restore`、`x2c.activity.unsupported_api`；
- 插件版本崩溃率（宿主崩溃平台按插件 ClassLoader/包名归因），超过阈值即执行回滚。

### 4.5 发布检查清单

- [ ] 私钥只在 CI 密钥库/HSM；宿主内置对应公钥
- [ ] `versionCode` 递增，未复用；`runtimeAbiVersion` 与目标宿主一致
- [ ] CDN 文件不可变，地址与 `config-entry.json` 一致
- [ ] 配置按宿主版本区间下发；先灰度小比例
- [ ] 监控看板与回滚预案就绪

---

## 5. 常见报错速查

| 报错/错误码 | 原因 | 处理 |
|---|---|---|
| 构建：`Unsupported Activity API on a plugin Activity` | 调用了代理表外的 Activity API | 换支持的 API，或确有需要时 `X2C.frameworkActivity(activity).xxx()` |
| 构建：`overrides ..., which the host container never forwards` | 重写了容器不转发的回调，永远不会被调用 | 删除重写，逻辑移到支持的回调 |
| 构建：`uses resource names that do not exist` | 代码里写死的资源名在插件（及宿主 `R.txt`）中不存在 | 按提示改名；可选资源先用 `hasResource` 判断；确认无误时加入 `x2c.ignoredResourceNames` |
| 构建：Unsupported XML / styleable / qualifier / vector | 资源超出插件模式支持范围 | 改写为支持的子集，或该页面留在宿主/普通模式 |
| 构建：AndroidX / AppCompat / Material | 插件第一阶段不支持 | 使用 framework 组件 |
| 构建：base class must be packaged / `@X2cPluginBase` | 父类链无法闭合 | 给共享 BaseActivity 加 `@X2cPluginBase`，或继承 `BasePluginActivity` |
| 构建：`which stays in the host and ...` | 被复制的 BaseActivity 用到了留在宿主的非 public 类/成员，或签名含该 Base 类的宿主方法 | 按提示加入 `@X2cPluginBase(include = ...)`，或改走不涉及该 Base 的 public 宿主接口 |
| 构建：`is a final method of the X2C runtime base class` | 业务方法与 runtime 基类的 final 方法同签名 | 改名 |
| 构建：`Plugin dependencies are class-only` | 依赖带有 Android/Java 资源、`META-INF/services`、assets 或 so | 改为 `compileOnly` 并由宿主提供 |
| 构建：`depends on Java 8 interface desugaring of host-owned interfaces` | 依赖了宿主接口的 default/static 方法或为其写了 lambda | 按报错在插件类中显式实现对应方法；lambda 改为显式类 |
| 运行：上报 `x2c.activity.unsupported_api` | 工具类把插件 Activity 当真实 Activity 调用了表外 API，已改在宿主容器上执行 | 确认语义正确，或显式传 `X2C.frameworkActivity(activity)` |
| `NOT_CONFIGURED` | 配置未返回、配置未包含该插件，或宿主升级后兜底失效 | 等 `applyConfig` 返回 `READY` 再打开入口 |
| `PENDING_RESTART` | 进程内已加载旧版本 | 正常现象，下次冷启动生效 |
| `SIGNATURE_INVALID` | 签名与宿主公钥不匹配或描述文件被改 | 检查发布私钥/宿主公钥是否成对 |
| `ABI_MISMATCH` | 插件与宿主 X2C 版本不一致 | 用宿主对应的 X2C 版本重新构建插件 |
| `DOWNGRADE_REJECTED` / `VERSION_REUSED` | 版本号回退或复用 | 回滚也要用更高的 versionCode 重新签名 |
| `DIGEST_MISMATCH` | 下载内容与描述文件不符 | 检查 CDN 文件是否被替换/截断 |
| `DOWNLOAD_TIMEOUT` / `DOWNLOAD_IO` / `DOWNLOAD_HTTP` | 网络或 CDN 问题 | 未完成文件会在下次 `applyConfig` 时续传；必要时调整超时配置 |
| `DISK_QUOTA` / `DISK_SPACE` / `PAYLOAD_TOO_LARGE` | 存储或大小限制 | 按产品调整 `PluginRepository.Config` |
| `LOAD_FAILED` | 组件注册、主题校验或宿主依赖缺失 | 看异常原因；常见为 themeKey 未注册、宿主类被混淆 |
| 构建：`Plugin native library ... was not built for <abi>` / `aligned to 4096 bytes` / `depends on libxxx.so` | so 放错 ABI 目录、未按 16 KB 对齐，或依赖了宿主/未打包的 so | 按 2.7 的规则重新编译或补齐依赖 |
| 构建：`declare native methods but the payload packages no native library` | 有 `native` 方法但没有 so | 把 so 放进 `jniLibs/<abi>/` 或配置 `x2c.nativeLibraryDirectories` |
| `NATIVE_ABI_UNSUPPORTED` | 载荷里没有当前进程 ABI 的 so（常见：宿主是 32 位进程，插件只带 `arm64-v8a`） | 插件补齐对应 ABI；服务端按宿主 ABI 下发 |
| `NATIVE_LIBRARY_INVALID` | 载荷 `lib/` 下有不是 `lib/<abi>/lib*.so` 的条目 | 只用 X2C 构建产物，不要手工改 JAR |
| `UnsatisfiedLinkError: ... couldn't find "libxxx.so"` | 由宿主类调用了 `loadLibrary`，或 so 不在该插件载荷里 | 在插件自己的类里调用；核对 `native-libs.json` |
| `ClassNotFoundException` / `NoSuchMethodError`（插件运行中） | 宿主缺少插件依赖的类/方法，或被 R8 移除 | 补 keep；服务端版本区间排除不兼容宿主 |
| 返回键直接退出插件页面 | Android 16 + targetSdk 36 不再回调 `onBackPressed()` | 按 2.4 注册 `OnBackInvokedCallback` |
| 宿主资源找不到 | 资源被压缩删除或名称不符 | `tools:keep` 或静态引用；核对 `inferredHostResources` |
| 旋转/切换深色模式后页面状态丢失 | 页面未声明对应的 `configChanges`，按原生默认行为被重建 | 在注解中声明 `configChanges` 自行处理（见 2.2），或把状态写进 `onSaveInstanceState` |
| 从通知/Deep Link 打开插件页“闪一下就关闭” | 插件不作为冷启动入口（设计如此） | 入口指向宿主页面（见 6.1） |
| 三方 SDK 报 `NameNotFoundException` 或识别不到 Activity | 插件页面直接调用了三方 SDK | 违反规范：改为调用宿主封装的接口（见 2.4） |
| 插件内某个 SDK 显示“未初始化” | 插件打包了宿主已有的库，形成两份静态状态 | 移除插件中的该依赖，改为调用宿主封装接口（见 2.4、6.3） |
| Android 8.0 以下 `NoClassDefFoundError: java.time...` | 插件未做库脱糖 | 避免相关 API（见 6.3） |

更多见 AI Skill 的 `references/troubleshooting.md`。

## 6. 已知限制与坑点

以下内容不会在构建期报错，或者只在特定场景出现，接入前请逐条确认。

### 6.1 页面与组件

| 坑点 | 影响 | 建议 |
|---|---|---|
| 配置变化默认重建页面；`configChanges` 通过注解声明（见 2.2），但 `windowSoftInputMode`、`taskAffinity`、`excludeFromRecents` 等其他 Manifest 属性无法按页面声明 | 未声明的配置变化（旋转、深色模式、字体缩放、语言）会**重建**页面，与原生默认行为一致；软键盘模式等只能运行时设置 | 视频/WebView/游戏页声明 `configChanges`；其他页面把状态写进 `onSaveInstanceState`；软键盘用 `getWindow().setSoftInputMode()`、方向用 `setRequestedOrientation()`；需要独立任务栈/不进最近任务的页面留在宿主 |
| 插件 Activity 的 `getComponentName()` 是插件类名，不在宿主 Manifest 中 | 依赖 `PackageManager.getActivityInfo()`、Activity meta-data 或 `instanceof AppCompatActivity/FragmentActivity` 的代码在插件页面上不成立 | 这正是**插件页面禁止直接调用三方 SDK**的原因（见 2.4）；能力由宿主封装接口提供 |
| **设计如此**：插件不作为冷启动入口。通知、桌面小组件、Deep Link、`PendingIntent` 直接指向插件页面时，进程被杀后冷启动，服务端配置未返回、插件未加载 | 容器直接关闭（上报 `x2c.plugin.container.restore`） | 这些入口一律指向宿主页面，由宿主在插件可用后再跳转 |
| 进程被杀后从最近任务恢复插件页面 | 同上，页面关闭并回到宿主，插件页面的保存状态不会恢复 | 关键流程（支付、表单）不要只依赖系统恢复；必要时由业务自行持久化草稿 |
| 容量：全进程同时存活的 `singleTask`/`singleInstance` 页面每种 `windowProfile` 各 8 个，同时使用的 Service 8 个 | 页面超出时以 `standard` 语义打开；Service 超出时 `startService` 返回 `null`、`bindService` 返回 `false`；均上报 `CONTAINER_POOL_EXHAUSTED` | 单实例页面和常驻 Service 跨插件合计规划，并监控该错误码 |
| Service 不支持 sticky、进程死亡后不自动重启；Receiver 只支持显式、非导出路由；Provider 仅同进程 | 依赖 `START_STICKY`、开机广播、跨应用 Provider 的功能无法放进插件 | 这些能力放在宿主，通过宿主接口供插件调用 |

### 6.2 资源与 UI

| 坑点 | 影响 | 建议 |
|---|---|---|
| 不支持资源 qualifier（`values-night`、`values-en`、`drawable-xxhdpi` 等） | 插件 UI 不能靠资源目录实现深色模式、多语言、多密度适配 | 在代码中根据 `uiMode`/`Locale` 选择不同的资源名，或把这类页面留在宿主 |
| 不支持插件自带 Activity 主题、自定义属性（styleable、`?attr/`）、vector/9-patch/动画 drawable；style 不能继承系统/AppCompat/宿主 style | 矢量图标、九宫格背景需要换实现；依赖 AppCompat 样式的布局需要改写 | 水波纹用 `<ripple>`、系统主题色用 `?android:attr/`；矢量图和九宫格图放宿主资源按名称引用，或位图走 CDN |
| 自定义 View 构造时拿不到真实 `AttributeSet` | 依赖 `obtainStyledAttributes` 初始化的自定义 View 无法直接接入 | 改为 setter 契约（`customViewsFile`） |
| 插件位图只能走 CDN，由宿主图片加载器加载 | 无网/弱网时插件图片不显示 | 宿主加载器提供占位图和磁盘缓存 |

### 6.3 类加载、依赖与构建

| 坑点 | 影响 | 建议 |
|---|---|---|
| 插件类优先加载：插件里打包了与宿主同名的类，以插件的为准 | 同一个库在宿主和插件各有一份时，单例、静态状态分裂成两份 | 插件不打包三方 SDK（规范禁止直接调用）；宿主业务库一律 `compileOnly`；只有插件私有的纯工具库才打进插件 |
| Kotlin 标准库、协程等 | 同上：要么由宿主提供（插件 `compileOnly` + 宿主 keep），要么插件私有打包（体积变大、身份独立） | 与宿主团队约定 Kotlin 版本；开启 `-Xjvm-default` 后接口 default 方法同样受脱糖边界检查 |
| 宿主开启 coreLibraryDesugaring 时，插件 D8 **不做库脱糖** | 插件调用 `java.time`、部分 `java.util.stream` 等 API 时，在 Android 8.0 以下设备运行期崩溃；**目前构建期不会报错** | 插件避免这些 API，或只在 API 26+ 分支中使用 |
| 宿主 R8 看不到插件的调用 | 插件依赖的宿主类/方法/资源被裁剪后运行期才报 `NoSuchMethodError` 等 | 按 3.5 补 keep，并用开启混淆的 release 包实测 |
| ClassLoader 不是安全沙箱 | 插件与宿主同进程同 UID，拥有宿主全部权限和数据访问能力 | 只下发受信发布方签名的插件；插件代码与宿主代码同等审查 |
| 插件 so 的崩溃是 native 崩溃 | 直接杀掉宿主进程，`X2cMonitor` 收不到任何事件；so 有问题时每次打开该页面都会崩 | 宿主的 native 崩溃平台按 so 名/路径（`files/x2c-plugins/<pluginId>/...`）归因到插件版本，作为服务端回滚依据；so 按需加载 |
| 一个 so 在进程内只能被一个 ClassLoader 加载 | 两个插件带同名 so 各自加载自己的副本，互不共享状态；与宿主同名时容易混淆崩溃归因 | so 名带上业务前缀，保证全应用唯一 |

### 6.4 下发与运行

| 坑点 | 影响 | 建议 |
|---|---|---|
| 插件存储只有进程内锁，没有跨进程锁 | 多进程应用若在多个进程中调用 `applyConfig`，清理和安装可能互相干扰 | 只在主进程初始化 `X2cPluginManager` 并应用配置；其他进程不要加载插件 |
| `load()` 在主线程校验整个载荷的 SHA-256 并创建 ClassLoader；带 so 时还会把已解压的 so 与载荷逐字节比对 | 插件越大首次打开越慢，大插件可能卡顿；所有 ABI 的 so 都在同一个载荷里，下载量随 ABI 数量增长 | 控制插件体积；只打包宿主实际使用的 ABI；在可接受的时机（如入口点击前的空闲时间）提前 `load()` |
| 冷启动时入口要等配置返回（新版本还要等下载） | 首屏插件入口可能短暂不可用 | 入口设计“加载中”状态；配置接口尽早发起 |
| 下载只在应用进程存活时进行，没有后台调度和网络类型策略 | 大插件在移动网络下也会下载；应用退到后台被杀后下载中断（下次续传） | 由宿主决定何时调用 `applyConfig`（例如仅 Wi-Fi 时下发大插件） |
| 宿主升级后首次启动若配置请求超时 | 超时兜底只认同一宿主版本，插件全部不可用 | 宿主升级后的首次启动尽量保证配置请求成功；入口有兜底 |
| 只固定一个发布方公钥，载荷未加密 | 私钥泄露需要发宿主新版本更换公钥；插件代码可被反编译 | 私钥放 HSM/CI 密钥库；敏感逻辑放服务端 |

### 6.5 验证覆盖现状

当前自动化与真机验证的范围有限，生产前建议在目标设备上补充：

- 真机：仅在 LG LM-V600 与 OPPO（Android API 37）上跑过完整链路，尚未覆盖 minSdk 附近版本、主流厂商矩阵、32 位设备；
- `LayoutInflater` 差分测试已具备，但尚未在真机上运行；
- 插件 native so：仅在 arm64 模拟器（Android API 30，4 KB 页）上验证过解压、加载、so 间依赖和 JNI 回调；
  尚未在真机、32 位宿主进程、16 KB 页设备以及 targetSdk 37（native 动态加载文件必须只读）下验证；
- 未在开启 R8 的宿主 fixture 上回归，未验证具体加固产品；
- AGP 兼容矩阵代表版本需联网获取 Gradle 发行版后完整运行；AGP 9 暂不支持。

## 7. 用 AI 助手接入

安装 Skill 后使用 [AI 接入提示词](AI_PROMPTS.md) 中的模板，覆盖评估、新建插件、存量页面迁移、
宿主接入、发布流水线、报错排查和 X2C 升级。
