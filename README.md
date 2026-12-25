# X2C Plugin

当前测试入口为一个 [三合一 Demo APK](docs/DEMO_SUITE.md)：全能力实验室、哔哩哔哩风格首页插件、普通 X2C API 工作台。构建任务：`:fixtures:consumer:assembleDebug`。

Application 共享、宿主初始化、Activity 主题和 ClassLoader 身份约定见 [宿主 Application 契约](docs/HOST_APPLICATION_CONTRACT.md)。当前组件 runtime ABI 为 9，旧载荷需重新构建。

将受控 Android library 的一部分 XML/resources 编译为 Java class，并输出可独立消费的 JAR。

当前实现是一个可运行的 strict MVP，而不是对任意 Android 资源系统的无损替代。插件模式遇到未知资源、qualifier、Manifest 组件或未锁定的图片时会失败；普通 AAR 模式会保留并正常合并 Library Manifest。

## 业务接入

- [业务接入指南](docs/INTEGRATION_GUIDE.md)：按插件开发、宿主接入、发布运维分角色的步骤、检查清单和报错速查
- [AI 接入提示词](docs/AI_PROMPTS.md)：评估、新建插件、存量迁移、宿主接入、发布流水线、排错、升级七类模板
- 发布签名：`scripts/sign-plugin-payload.sh` 生成描述文件、签名和服务端配置条目

## 架构与设计

- [整体架构与完整设计](docs/ARCHITECTURE.md)
- [总体架构图](diagram/x2c-architecture/overall-architecture.svg)
- [plugin/normal 双模式构建流程图](diagram/x2c-architecture/build-flow.svg)
- [动态插件安装与运行时序列图](diagram/x2c-architecture/runtime-sequence.svg)
- [Activity 插件设计](docs/ACTIVITY_PLUGIN.md)
- [Android 插件组件协议](docs/PLUGIN_COMPONENTS.md)
- [插件下发、加载与可观测性](docs/PLUGIN_DELIVERY.md)
- [pluginMode 安全切换指南](docs/PLUGIN_MODE.md)
- [gscandroidkit OAuth 插件化兼容改造与跨项目验收](docs/CHANGESET_GSC_OAUTH_PLUGINIZATION.md)

## AI Agent 接入 Skill

仓库提供标准 `SKILL.md` 包 [x2c-android-integration](skills/x2c-android-integration/SKILL.md)，
用于让 Codex、Claude Code、Cursor、Gemini CLI、GitHub Copilot 与 OpenCode 完成能力说明、环境预检、
plugin/normal 安全接入、构建产物后检、设备验证及故障恢复。Skill 内的检查脚本只读目标项目；实际改动、
构建、安装、提交和发布仍遵循用户对 Agent 的明确授权。

按项目安装，推荐只安装团队实际使用的工具：

```bash
python3 scripts/install-x2c-skill.py \
  --tool codex --tool claude \
  --scope project --target /path/to/android-project

# 同时安装到当前支持的全部项目目录
python3 scripts/install-x2c-skill.py --tool all --scope project --target /path/to/android-project

# 校验已安装副本与仓库版本一致
python3 scripts/install-x2c-skill.py --tool codex --tool claude \
  --scope project --target /path/to/android-project --check
```

个人级安装使用 `--scope user`。安装器不会隐式覆盖不同版本；显式 `--replace` 时会先将旧目录移动为
带时间戳的 backup，再原子安装新副本。安装后可直接请求：

```text
使用 $x2c-android-integration 对 :feature 和 :app 做 plugin 模式预检并给出安全接入方案。
```

更多场景的完整模板见 [AI 接入提示词](docs/AI_PROMPTS.md)。

## 编译器结构

对外入口固定为 `dev.x2c.compiler.ResourceCompiler`；原有 overload 保持兼容，新增带 `pluginMode` 的完整入口。实现位于 `dev.x2c.compiler.resource`，按稳定流水线拆分：

| 层 | 主要类 | 职责 |
|---|---|---|
| orchestration | `ResourceCompilationEngine` | 只控制扫描、解析、校验、生成和报告顺序 |
| discovery/model | `ResourceScanner`、`ResourceModel`、`ResourceSymbols`、`SyntheticIdAllocator` | 确定性输入、完整 R2 符号、稳定 ID |
| parser | `ValuesResourceParser`、`ColorResourceParser`、`DrawableResourceParser`、`LayoutResourceParser` | XML 到 model；不生成 Java |
| registry | `FrameworkViewRegistry`、`CustomViewRegistry` | framework/custom View、属性和 LayoutParams contract 的单一事实源 |
| generator | `*SourceGenerator`、`LayoutEmitter` | model 到 Java；不读取 XML |
| infrastructure | `XmlSupport`、`ResourceValueParser`、`JavaExpressions`、`FileSupport` | 安全 XML、typed value、Java 表达式、文件与摘要 |
| report/lock | `CompilationReportWriter`、`AssetLockVerifier` | 报告和 bitmap lock 的独立边界 |

新增资源类型时应先扩展 model，再分别增加 parser 和 generator；新增 framework View/属性只修改 registry 与对应 emitter。不要让 parser 直接写源码，也不要让 generator 重新读取 XML。包级依赖约束同时记录在 `resource/package-info.java`。

## 三种构建产物

| 产物 | 内容 | 用途 |
|---|---|---|
| `codegen.jar` | JVM `.class` | 作为 Android/JVM 构建依赖；Android 构建时由 D8 转为 DEX |
| `activity-plugin.jar` | 父类/callsite 已转换的 JVM `.class` | Android 插件组件的 D8 输入与静态审计产物 |
| `codegen-dex.jar` | `classes.dex`（必要时分包）与可选 so | Android 运行时通过 `DexClassLoader` 加载 |

普通 class JAR 不能被 Android Runtime 直接执行。Android 的 `DexClassLoader` 需要 DEX，因此插件单独提供 D8 任务。两种产物都不包含 `res/`、`assets/`、Android Manifest 或 resource table。

## 当前支持

- 双 ID 模式：plugin 模式生成稳定 synthetic R2；normal 模式由模块 Provider 按名称解析并缓存宿主真实资源 ID
- 完整 R2 namespace：覆盖当前编译器支持的 `id/layout/string/color/drawable/dimen/bool/integer/array/plurals/fraction`，不再生成重复的 `X2cIds`
- 字符串文本按 AAPT2 规则处理：引号外空白折叠并去除首尾空白，`"..."` 内原样保留，未转义的 `'` 构建期失败；`getString(name, args)` 识别完整 `java.util.Formatter` 语法（`%.2f`、`%,d`、`%1$s`、`%%` 等）
- 属性设置顺序与 View 的 XML 构造器一致：先 background 再 padding；`padding` 优先于单边，未声明的边保留控件/背景已有 padding；非负 `layout_margin` 优先于所有单边与 start/end，负值视为未设置
- values: `string`、literal `color`、`bool`、`integer`、`dimen`、`fraction`、`string-array`、`integer-array`、typed `array`、`plurals` 数据和 `<item type="id">`
- color: `res/color` selector（完整状态集合、alpha、default-last）生成 `ColorStateList`
- layout: 每个 `res/layout/*.xml` 都生成独立 factory；本地 `<include>` 按 Android 的 id/visibility 与整组 LayoutParams 规则在编译期展开，并拒绝未知或拼错的 include-site 属性；业务以自身 Class 自动发现模块，并通过 `X2cResources.setContentView/inflate` 使用布局
- custom View/ViewGroup: 声明式构造策略、`<view class="...">`、`frameworkBase` 属性继承、类型化 setter/field、父容器 LayoutParams contract
- drawable: rectangle/oval/line/ring `shape`，支持 solid/gradient、四角半径、虚线 stroke、size、padding；状态 `selector` 支持淡入淡出、镜像、扩展 state 与内联 shape
- drawable composition: `layer-list`、`inset`、`clip`、`scale`、`rotate`、`level-list`，统一执行未知引用、循环和异步 bitmap 混用检查
- bitmap: plugin 模式把 PNG/JPEG/WebP/GIF/AVIF 转为 HTTPS CDN 元数据；normal 模式保留 AAR 位图并通过宿主 `Resources` 同步读取
- resources facade: `getText/getString/getQuantityText/getQuantityString`、color/state list、boolean/integer、dimension/pixel offset/pixel size/fraction、text/string/int/typed array、drawable，以及 optional `findIdentifier/hasResource`
- 安全 XML parser: 禁止 DTD、外部实体和外部 schema
- 确定性 class JAR: 固定 entry 顺序和时间戳，只收集当前 variant 的 Java/Kotlin/Scala project `.class`
- class contract verifier: plugin 模式拒绝业务 bytecode 中的非系统 `R`/`R$*`、`TypedArray/styleable` 和动态资源查询；normal 模式允许 `Resources.getIdentifier` 以支持宿主资源绑定，其余约束保持
- 可选 DEX JAR: 使用 Android SDK D8 生成 `classes.dex`
- 插件组件公共根：`x2c-plugin-base` 由宿主唯一持有；业务 `BaseActivity` 可用
  `@X2cPluginBase` 从 `compileOnly project` 提取最小插件私有转换单元；未复制的
  analytics/账户/网络等业务依赖由 PluginClassLoader 自动回退到宿主 ClassLoader
- 组件代理：四种 Activity launchMode、started/bound Service、normal/ordered Receiver、虚拟 ContentProvider 安全子集
- 生命周期观察：通过 `X2C.registerActivityLifecycleCallbacks(...)` / `unregisterActivityLifecycleCallbacks(...)` 统一注册，普通 Activity 原样投递，插件容器映射为业务 delegate；支持定义加载器隔离及 API 29+ pre/post 回调，宿主原生注册不受影响，详见 [统一生命周期入口](docs/HOST_APPLICATION_CONTRACT.md#统一-activity-生命周期注册入口)。

通用 View 属性覆盖：ID、宽高、weight、gravity、margin、padding、background/tint/foreground、visibility、enabled/click/focus、content description/tag/tooltip/transition、alpha/elevation/rotation/scale/translation/min size、layout direction、over-scroll 和常用 accessibility 属性。TextView 家族增加文本、hint、行数、字体样式、ellipsize、inputType/IME、compound drawable/padding；plugin 模式的 CDN bitmap 不能同步作为 compound drawable，normal 模式本地 bitmap 则通过系统 Resources 读取。ImageView 家族增加 src/scale/tint；CompoundButton、ProgressBar/SeekBar/RatingBar 也有对应 typed setter。

framework 静态 children 容器覆盖 `LinearLayout`、`FrameLayout`、`RelativeLayout`、`GridLayout`、`TableLayout/TableRow`、`RadioGroup`、两类 ScrollView、ViewAnimator 家族、Toolbar、ActionMenuView 及常见 framework 复合容器；分别生成真实的 Linear/Frame/Relative/Grid/Table/Radio/Toolbar/LayoutParams 和 Relative rule/Grid spec。`ListView`、`GridView`、`Spinner` 等 AdapterView 虽是 ViewGroup，但其 child 由 adapter 管理，因此作为 XML 静态父节点会明确失败。

View 上的 `style="@style/..."`/`textAppearance` 在构建期展开（仅插件 style、`android:` 属性），`?android:attr/...`
运行时按页面主题解析，`<ripple>` 通过公开构造生成。以下插件自带资源内容继续直接失败：resource qualifier、Activity
theme、styleable/自定义 `?attr`、继承系统或 AppCompat 的 style、vector/nine-patch/animated-vector、Data/View Binding、`<merge>`、Manifest 资源入口、重复 overlay 资源和未知标签/属性。它们需要 AAPT2 resource table、theme/configuration 或专用运行时协议，不能用普通 class 常量无损替代。Activity 的宿主预埋真实 theme 是独立组件协议，不代表插件 style XML 已转为 class。

`plurals` 生成显式 `Quantity` API，由调用方提供 CLDR quantity；它不会伪装成 `Resources.getQuantityString()` 的 locale 自动选择。`ring` 的显式 innerRadius/thickness 只在 `x2c.minApi >= 29` 时允许，因为更低版本没有对应 public API。

## 使用

在 Android library 中应用插件：

```kotlin
plugins {
    id("com.android.library") version "8.11.1"
    id("dev.x2c.codegen") version "0.3.0-SNAPSHOT"
    id("dev.x2c.activity-plugin") version "0.3.0-SNAPSHOT"
}

dependencies {
    // 动态 plugin library 不把 runtime 打入 payload；宿主使用 implementation。
    compileOnly("dev.x2c:x2c-runtime:0.3.0-SNAPSHOT")
    compileOnly("dev.x2c:x2c-plugin-runtime:0.3.0-SNAPSHOT")
    compileOnly("dev.x2c:x2c-plugin-base:0.3.0-SNAPSHOT")
    // 可选：较大业务 project 无需拆 module；只复制被入口继承的最小 base 转换单元。
    compileOnly(project(":business-base"))
}

android {
    namespace = "com.example.library"
    compileSdk = 36
}

x2c {
    pluginMode.set(true)
    // 服务端 catalog 和宿主安装时使用的稳定身份；同时安装的插件必须唯一。
    pluginId.set("com.example.library")
    generatedPackage.set("com.example.library.generated")
    assetLockFile.set(layout.projectDirectory.file("x2c-assets.lock.json"))
    customViewsFile.set(layout.projectDirectory.file("x2c-custom-views.json"))
    minApi.set(21)
}
```

组件配置只有这一份 `x2c {}` DSL；`pluginId` 已直接合入其中，不再创建或识别
`x2cActivity {}`。业务 base project 只需额外以 `compileOnly` 获得 marker annotation：

```kotlin
dependencies {
    compileOnly("dev.x2c:x2c-plugin-api:0.3.0-SNAPSHOT")
}
```

宿主必须持有唯一的 runtime：

```kotlin
dependencies {
    implementation("dev.x2c:x2c-runtime:0.3.0-SNAPSHOT")
    implementation("dev.x2c:x2c-plugin-loader:0.3.0-SNAPSHOT")
    implementation("dev.x2c:x2c-plugin-runtime:0.3.0-SNAPSHOT")
    implementation("dev.x2c:x2c-plugin-base:0.3.0-SNAPSHOT")
}
```

插件宿主在真实 `Application` 中同时初始化 X2C 和不可变 Activity 主题表：

```java
X2C.init(
        this,
        PluginHostConfig.builder()
                .defaultActivityTheme(R.style.HostPluginDefault)
                .activityTheme("commerce.detail.light.v1", R.style.HostPluginCommerceDetail)
                .activityTheme("commerce.dialog.v1", R.style.HostNativeTranslucentDialog)
                .activityTheme("video.home.dark.v1", "HostPluginVideoDark")
                .build());
```

插件 Activity 只声明稳定 key 与固定窗口结构，例如
`@X2cPluginActivity(themeKey = "commerce.dialog.v1", windowProfile = PluginWindowProfile.TRANSLUCENT)`，
不携带宿主资源 ID；未声明 `windowProfile` 时默认 `OPAQUE`。直接传
`R.style` 是发布构建的首选；字符串重载只接受宿主本地 style entry，并在首次初始化时通过
`getIdentifier(name, "style", hostPackage)` 解析一次。只被名称访问的 style 必须有宿主静态引用或
`tools:keep`，避免 resource shrinker 删除。宿主原生 Style 可以直接注册，不要求改写 parent；runtime
会把它分类为 `OPAQUE` 或 `TRANSLUCENT`，并在插件安装时与注解声明匹配。缺失 key、非 style、Profile
不匹配以及 floating/NoDisplay/ActionBar 结构都会明确失败。也可分别继承
`@style/X2cPluginContainer.Opaque` 或 `@style/X2cPluginContainer.Translucent`。所有 qualifier 变体必须
保持相同窗口结构；runtime 在每次实际应用主题前会按当前 Configuration 重新校验，插件运行期
`setTheme()` 也只能切换到相同 Profile 的已注册 Style。插件 Manifest 仍不得声明 Activity theme。

普通 AAR 模式不读取 `themeKey`：Activity 由 Android framework 原生创建，优先使用合并后 Manifest
中 Activity 自身的 `android:theme`，未声明时才继承 application theme。因而同一份 Activity 源码可以
保留插件注解，但 `pluginMode=false` 时注解只作为无运行时效果的编译标记。

`BasePluginActivity/BasePluginService` 是插件 delegate 专用的宿主持有根，不是原生宿主组件的普通
framework 基类。原生宿主 Activity 不能继承 `BasePluginActivity`；两端需要复用的业务逻辑应放在
不依赖 Activity 身份的 controller/helper，再由各自的薄 base 调用。完整边界见
[Android 插件组件协议](docs/PLUGIN_COMPONENTS.md)。

插件源码并非必须直接继承 `BasePluginActivity`。在业务 base project 中给 Activity 根添加
`@X2cPluginBase`，并让插件以 `compileOnly(project(":business-base"))` 编译；组件插件会从 compile classpath
中只选择实际出现在插件 Activity 父类链上的标注根、Activity 父类以及必须同 ClassLoader 的
nest/内部类，复制进 payload 后统一转换。其他插件私有实现必须通过
`@X2cPluginBase(include = {...})` 显式补充；未复制的 compileOnly 业务引用保持原字节码引用，运行时在
插件 JAR 查找失败后直接由宿主 ClassLoader 加载，无需额外注解或初始化。
因此同一份 library 可以由宿主 `implementation` 得到普通 `BusinessBaseActivity -> Activity`，插件则把
私有副本改为 `BusinessBaseActivity -> PluginActivity`。无需把业务 project 拆成只有一个 Activity 的 module；
analytics/账户/网络 SDK 不会因为 BaseActivity 的普通引用而自动进入 payload。BaseActivity 本身的 identity
和静态字段仍按插件隔离；未进入 payload 的依赖由所有插件共享宿主 identity 和静态状态。

跨 ClassLoader 使用的类和成员应保持 `public`。宿主必须实际包含插件运行时需要的 compileOnly 依赖；
否则首次解析该类或成员时会正常抛出 `ClassNotFoundException`、`NoClassDefFoundError` 或
`NoSuchMethodError`。由于宿主 shrinker 无法看到服务端后发插件的调用，`x2c-plugin-runtime` 已通过
consumer rules 保留 X2C 的动态 ABI；生产应用仍须为插件直接调用的宿主业务类和成员提供 keep rules
和版本兼容策略。

第一阶段会拒绝选中闭包中的 Android resources API、`R`/`TypedArray`、依赖 AAR 自带的 JNI 库、重复 class、宿主 X2C runtime
副本以及 AndroidX/AppCompat/Material。未标 `@X2cPluginBase`、因而只存在于宿主 ClassLoader 的普通
BaseActivity 仍不能作为插件父类；平台和 X2C runtime/API/base/loader 继续 parent-first。每个依赖 class 集的 SHA-256、
数量和 ownership 会进入组件构建报告；签名 descriptor 只绑定组件 runtime ABI、依赖闭包摘要和 payload
摘要，不枚举或限制插件可引用的宿主业务类。

### 两种资源 ID 模式

| 配置 | R2 形态 | 资源边界 | 适用场景 |
|---|---|---|---|
| `pluginMode=true`（默认） | 编译期 `public static final int` synthetic ID；View ID 使用 `0x70xxxxxx` | 插件声明资源优先；插件未声明的受支持 value/drawable 可回退宿主 | 动态插件、纯 class payload |
| `pluginMode=false` | 无状态查询方法，例如 `R2.id.title(context)`；内部委托模块 Provider | 原始资源必须正常合并进宿主 | 普通 Android library 集成 |

完整的命令行切换、依赖/Manifest 检查表和回归命令见
[pluginMode 安全切换指南](docs/PLUGIN_MODE.md)。

`dev.x2c.activity-plugin` 可以保留在双模式 module 中：normal 模式不会执行组件转换。若误调用
`x2cTransform<Variant>Activities`、`x2c<Variant>Jar` 或 `x2c<Variant>DexJar`，仍会硬失败；统一入口
`x2cBuild<Variant>` 会根据 `pluginMode` 只选择正确产物。动态组件插件同一 `pluginId` 在进程内只允许安装一次；热卸载和同进程替换因无法
证明所有 framework 生命周期均已结束而 fail closed，升级必须在新进程中完成。

normal 模式不再生成静态可变 ID 字段，也没有 `R2.init()`。`X2cResourceProviderImpl` 是唯一宿主 ID
解析入口：它先校验当前模块的资源名称白名单，再按需调用一次
`Resources#getIdentifier()` 并缓存结果。多个 Activity 共享同一宿主 resource table 和模块 Provider，
不会互相覆盖 ID。兼容代码可写 `findViewById(R2.id.title(activity))`，但业务推荐直接使用
`resources.id("title")` 或 `resources.requireView(root, "title", TextView.class)`，从而完全不依赖 generated 包。
normal ID 仍不是 Java compile-time constant，不能用于 `switch case` 或 annotation；查询结果为 0 时抛
`Resources.NotFoundException`。R2 查询只在首次访问时进入模块初始化锁；初始化完成后通过 volatile 快路径
直接访问 Provider，已缓存的资源 ID 查询同样不再加锁。

plugin 模式的 `R2.id` 使用专用 `0x70xxxxxx` 空间：可用于 `View#setId`、`findViewById`、
`View#setTag(int, Object)` 和依赖 View ID 的 LayoutParams 关系；24 位稳定 hash 包含 generated package，
模块内碰撞会在构建期失败。它没有 `resources.arsc` 条目，不能传给宿主 `Resources#getResourceName`，
也不能代替 string/drawable 等资源的 `X2cResources` 查询。

plugin 模式的 generated module 会在宿主 runtime 中安装轻量 plugin-first Provider。string/color/bool/
integer/dimen/fraction/array/drawable 若已由插件声明，始终使用插件 generated class/CDN；仅当插件未声明时，
才调用 `Resources.getIdentifier(name, type, context.getPackageName())` 读取宿主资源。typed `Object[]` 与基于
语法类别的 plurals 无法无损映射 Android API，继续保持插件专属。`id`、`layout` 始终使用插件 synthetic ID，
即使宿主存在同名资源也不会回退。`getIdentifier()`/`findIdentifier()` 对插件已声明资源返回 synthetic ID，
对插件未声明的受支持 value/drawable 返回宿主真实 ID。`pluginMode=false` 不创建这层 Provider，继续完全使用
标准 AAR/Resources 流程。宿主中只被动态名称访问的资源可能被 resource shrinker 删除，应通过宿主静态引用
或 `tools:keep` 保留。

当前宿主兜底有两个入口：插件业务使用 `X2cResources.getString/getDrawable/...` 请求宿主独有名称；
plugin mode 的布局 XML 中，本地不存在的 string/color/bool/integer/dimen/drawable 会自动推断为宿主依赖。
`report.json.inferredHostResources` 记录精确依赖集，模块初始化会在注册 provider/layout 前逐项验证当前宿主；
缺失名称会立即终止模块加载。normal mode 不参与推断，未知引用仍在构建期失败。生成 drawable 内部引用也必须
完全解析到插件资源模型，避免 drawable 图在不同宿主版本上改变语义。

Gradle 插件会在 Android namespace 下生成 `x2c.X2cModuleBootstrap`。宿主已经加载插件入口类后，
runtime 会沿入口类包路径找到 bootstrap、初始化内部 `X2cModule` 并返回不暴露模块名称的句柄：

```java
Class<?> pluginEntry = pluginClassLoader.loadClass("com.example.library.PluginEntry");
X2cResources resources = X2C.loadModule(applicationContext, pluginEntry);
```

bootstrap 必须和业务 anchor 来自同一个 ClassLoader，避免 plugin loader miss 后错误认领宿主模块。
插件业务代码直接使用 `X2C.resources(MyPluginClass.class)`，无需声明 module name 或引用 generated 类。

普通 AAR 不需要插件安装器或插件主题表，但宿主仍使用同一个 `X2C.init(...)` 入口，并省略
`PluginHostConfig`；之后传入 Context 和
任意 library 业务类即可从应用 ClassLoader 按需初始化对应 module：

```java
@Override public void onCreate() {
    super.onCreate();
    X2C.init(this);
}
```

在真实 Application/加固环境准备完成后初始化；可显式传入 `X2C.init(application, stableHostLoader)`。
普通 baseContext 尚未关联真实 Application 时会明确报错。初始化必须早于第一次 X2C
资源访问或插件 ClassLoader 创建。loader、generated bootstrap、Activity 和每次资源查询都不再重复调用
`X2C.init`。每个 generated module 仍会在首次装载时注册一次自己的 Provider/Layout，这与进程级初始化
是两个不同生命周期。

```java
X2cResources resources = X2C.resources(activity, MyLibraryActivity.class);
resources.setContentView(activity, "activity_login");
```

带 moduleName/moduleClassName 的旧 API 继续保留用于兼容和诊断，但不再是业务推荐入口。

Library Activity 仍在自己的 Manifest 中声明，由宿主正常合并，并通过普通显式 Intent 跳转。

任务和输出：

```text
x2cGenerateRelease  -> build/generated/java/x2cGenerateRelease/
                    -> build/reports/x2c/release/report.json
                    -> build/reports/x2c/release/assets-candidates.json
x2cReleaseJar       -> build/outputs/x2c/release/codegen.jar
x2cTransformReleaseActivities
                    -> build/outputs/x2c/release/activity-plugin.jar
                    -> build/reports/x2c/release/activities.json
x2cReleaseDexJar    -> build/outputs/x2c/release/codegen-dex.jar
x2cBuildRelease     -> pluginMode=true: x2cReleaseDexJar
                    -> pluginMode=false: assembleRelease/AAR
```

推荐使用统一入口，避免 CI 自己拼接错误任务：

```bash
# Gradle：同一个任务，根据 property 选择可加载 DEX JAR 或普通 AAR
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=true
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=false

# CLI wrapper：会额外校验报告模式和最终压缩包结构
./scripts/build-x2c-artifact.sh --module :library --mode plugin --variant release
./scripts/build-x2c-artifact.sh --module :library --mode normal --variant release
```

脚本也接受 `X2C_MODULE`、`X2C_BUILD_MODE`、`X2C_VARIANT` 环境变量；显式 CLI 参数优先。
plugin 输出是 Android 可直接交给 `DexClassLoader` 的 `codegen-dex.jar`（内部只有 DEX 和可选 so），normal
输出是保留 Manifest/resource table/本地资源的 AAR。

`x2cGenerateRelease` 的规范源码目录是 `build/generated/java/x2cGenerateRelease/`；debug 对应
`build/generated/java/x2cGenerateDebug/`。两个 variant 不共享生成目录，也不会再同时留下旧的
`build/generated/sources/x2c/<variant>`。

`x2cReleaseJar` 不会触发 AAR 打包。插件使用 AGP 3.5–8.x 共同提供的 public legacy Variant API
`registerJavaGeneratingTask` 将目录导出到 Android Studio Gradle Model；插件还显式对当前 variant 的
`JavaCompile` 执行 `source(generatedDirectory)` 与 `dependsOn(x2cGenerate<Variant>)`，避免 IDE/AGP resync
只保留 model 目录却丢失实际编译边。`sourceSets` Gradle 报告只列静态 DSL source set，不列
variant generated source，因此不能用它判断 IDE/JavaCompile 是否已接线；应检查当前 Build Variant 对应的
`x2cGenerate<Variant>` 目录或直接运行对应编译任务。

兼容测试还会直接读取 Android Studio 使用的 AGP v2 Tooling Model，并断言 release artifact 的
`generatedSourceFolders` 包含 `x2cGenerateRelease`，不是只验证命令行 Javac。

Android Studio 只索引当前选中的 Build Variant。若选择 debug，跳转目标是 `x2cGenerateDebug`，而不是
`x2cGenerateRelease`；执行一次 Build/`x2cGenerateDebug` 后即可导航生成源码。

## AGP 兼容范围

插件主字节码为 Java 8（class major 52），生成源码也兼容旧 Javac。当前真实构建矩阵：

| AGP | Gradle/JDK | 结果 |
|---|---|---|
| 3.5.4 | Gradle 5.4.1 / JDK 8 | generated source、JavaCompile、R2/runtime、Activity transform/registry、class/DEX JAR 通过 |
| 4.1.3 | Gradle 6.5 / JDK 8 | 同上 |
| 7.3.1、7.4.2 | Gradle 7.5 / JDK 11 | 同上 |
| 8.0.1、8.1.0 | Gradle 8.2.1 / JDK 17+ | 同上 |
| 8.3.1、8.5.2、8.7.3、8.9.1 | Gradle 8.4/8.7/8.9/8.12 / JDK 17+ | 同上 |
| 8.11.1、8.12.3、8.13.1 | Gradle 8.13 / JDK 17+ | 同上 |

3.5.x–8.x 使用同一条公共 API 契约，不依赖仅在新 AGP 存在的 `androidComponents`/`ScopedArtifacts`
类，避免插件在旧 AGP 启动时发生 `NoClassDefFoundError`。AGP 3.x 会把 Android `R.class` 编入 Javac
目录，打 JAR 时会显式过滤它，并继续扫描所有保留 class 对 `R/TypedArray` 等资源运行时 API 的引用。
DEX 任务会读取各 Build Tools `d8.jar` 的 classfile 版本，选择当前 Gradle JVM 能执行的最新 D8，避免
JDK 8/11 工程误选只支持更高 Java 版本的新版 D8。

插件不再全局关闭 AGP resource pipeline，因为 normal 模式必须把资源合并到宿主。跨全部版本保证物理上
不含资源的是 `x2c<Variant>Jar` 与 `x2c<Variant>DexJar`；plugin 模式使用它们作为发布物，normal 模式则
必须把原 Android library/AAR 的资源正常交给宿主，不能只分发脱离 resource table 的 JAR。

完整兼容矩阵可运行：

```bash
X2C_OFFLINE=true ./scripts/verify-agp-compatibility.sh
```

## X2C 布局入口

每个 `res/layout/*.xml` 都会同时生成：

- R2 layout：plugin 模式生成 `R2.layout.<name>` 稳定常量；normal 模式生成可选兼容方法
  `R2.layout.<name>(context)`，并由 Provider 返回宿主真实 layout ID。
- `X2cLayouts.<name>(context)`：单布局的底层 factory。
- `X2cResourceProviderImpl`：把 R2、values、drawable 等内部实现适配到 runtime 中间层。
- `X2cModule`：注册 provider、CDN 图片元数据和全部 layout factory。
- `<android namespace>.x2c.X2cModuleBootstrap`：让 runtime 从业务 Class 自动发现上述内部模块。

不会再生成与宿主 runtime 重名且重复的 generated `X2C.java`。`X2cValues`、
`X2cColorStateLists`、`X2cDrawables`、`X2cImages`、`X2cLayouts` 也只在模型中确实存在对应内容时生成；
其中 `X2cImages` 是 package-private 的 CDN metadata/layout bridge，不再暴露重复的 loader/cancel API。
始终保留的最小注册骨架是 `R2`、`X2cResourceProviderImpl`、`X2cModule` 和自动发现 bootstrap。

这些都是生成实现，业务源码不应 import。宿主加载模块后，业务只使用 `x2c-runtime`。推荐由顶层
`X2C` 承担布局动作，由模块句柄承担 value/drawable/ID 查询：

```java
X2cResources x2c = X2C.resources(MyPluginActivity.class);
x2c.setContentView(activity, "activity_login");

View title = x2c.requireView(activity.getWindow().getDecorView(), "title", TextView.class);
View detached = x2c.inflate(context, "row_account", parent, false);
View attached = x2c.inflate(context, "panel_account", parent, true);
String message = x2c.string("welcome_message", userName);
int accent = x2c.color("accent");
```

与原版 X2C 一致，三参数 `inflate(context, layoutId, parent)` 在 `parent != null` 时默认 attach。由于本项目的目标产物不包含 XML、resource table 或 `res/`，未知 layout ID 会明确抛出异常，不会回退到 `LayoutInflater.inflate(resourceId)`。

`dev.x2c.runtime.X2C` 是宿主唯一 runtime。新业务不得依赖 generated R2；plugin R2 服务生成实现，
normal R2 只保留无状态兼容查询门面。此前重复的 generated `X2C` 门面和 `X2cIds` 均已移除。

`X2cResourceProviderImpl` 仍然必要：它保存当前模块的资源名称白名单，以及“名称 → 编译后 Java
value/drawable”分发表。plugin 模式由宿主 runtime 的 plugin-first wrapper 先查询该白名单：命中即委托
插件分发表，未命中的受支持 value/drawable 才查询宿主；插件声明资源的 `getIdentifier()` 返回 generated
`R2` synthetic ID。normal 模式不创建 wrapper，而是先用
生成白名单阻止越权查询，再按资源名称首次访问时调用宿主
`context.getResources().getIdentifier(name, type, context.getPackageName())`，结果缓存在模块 Provider 中，
返回 0 时抛 `Resources.NotFoundException`。`R2.init()` 已删除，生成布局、normal R2 兼容方法和业务
`X2cResources` 都收敛到同一个 Provider。Provider 仍不能整体移到 runtime：runtime 不知道每个模块声明过
哪些名称，也不能为无 resource table 的 plugin 模式合成 ID 或持有模块专属 value/drawable 分发表。
通用数组、文本、像素换算和 optional lookup 继续由 `X2cResourceProvider` default method 复用。

这些 API 只覆盖编译器声明支持的资源子集。`openRawResource`、`getXml/getLayout` 返回 XML parser、
`obtainTypedArray/obtainAttributes`、theme/style、density/qualifier 自动选择等需要完整 AAPT2 Resources 语义的
方法不会伪装实现；遇到这类需求应继续使用 normal AAR 的 Android `Resources`。

## 自定义 View 与任意 ViewGroup

自定义 View 必须通过 JSON 明确声明，生成器不使用反射，也不猜测构造函数或 setter：

```json
{
  "schema": 1,
  "views": [{
    "tag": "com.example.widget.StatusView",
    "frameworkBase": "TextView",
    "constructor": "CONTEXT_ATTRS_DEF_STYLE",
    "attributes": [
      { "name": "label", "setter": "setLabel", "type": "STRING" },
      { "name": "accent", "setter": "setAccent", "type": "COLOR" },
      { "name": "spacing", "setter": "setSpacingPx", "type": "DIMENSION_INT" }
    ]
  }]
}
```

`frameworkBase` 可选，用于声明自定义类实际继承的受支持 framework View 类型；例如 `TextView` 会让生成器
校验并生成 text、compound drawable 等 TextView 公共属性，同时仍直接构造原自定义类。它不是任意父类名，
必须是当前 framework registry 中已支持的标签。

构造策略：

| 配置 | 生成代码 |
|---|---|
| `CONTEXT` | `new View(context)` |
| `CONTEXT_ATTRS` | `new View(context, null)` |
| `CONTEXT_ATTRS_DEF_STYLE` | `new View(context, null, 0)` |

setter/field 类型包括 `STRING`、`COLOR`、`DIMENSION` (float px)、`DIMENSION_INT` (rounded int px)、`BOOLEAN`、`INTEGER`、`FLOAT`、`GRAVITY`、`DRAWABLE` 和 `IMAGE_ASSET`。其中 `DRAWABLE` 接收已编译的同步 shape/selector；`IMAGE_ASSET` 接收宿主 runtime 的 `dev.x2c.runtime.ImageAsset`，自定义 View 不再依赖 generated `X2cImages` 类型。

自定义 ViewGroup 不受 `LinearLayout` 继承限制。任何 framework、AndroidX 或业务 ViewGroup 都可以声明父容器 contract：

```json
{
  "tag": "com.example.widget.FlowLayout",
  "constructor": "CONTEXT",
  "container": {
    "layoutParamsClass": "com.example.widget.FlowLayout.LayoutParams",
    "layoutParamsFactoryClass": "com.example.widget.FlowLayout.ParamsFactory",
    "layoutParamsFactoryMethod": "create",
    "marginLayoutParams": true,
    "childrenFinishedSetter": "onX2cChildrenReady",
    "layoutAttributes": [
      { "name": "layout_span", "setter": "setSpan", "type": "INTEGER" },
      { "name": "layout_pinned", "field": "pinned", "type": "BOOLEAN" }
    ]
  }
}
```

- `"container": {}` 使用通用 `android.view.ViewGroup.LayoutParams(int, int)`。
- 自定义 LayoutParams 默认直接调用 `(int width, int height)`；特殊构造方式通过 public static factory `(Context, int, int)` 声明。
- `marginLayoutParams: true` 表示目标类型继承 `ViewGroup.MarginLayoutParams`，生成器会处理全部标准 `layout_margin*`。
- 父容器专属 `layout_*` 必须逐项映射为 setter 或 public field；未知属性在生成阶段失败。
- 子树先完整构造并挂到该容器，之后调用可选的 public children-finished hook，最后才把该容器挂到外层父节点。
- 生成代码全部是直接构造、调用和字段赋值，不使用反射；错误的 ViewGroup、factory、setter 或字段签名会在 Android JavaCompile 阶段明确失败。

当前 contract 面向能够用 `addView(child, layoutParams)` 表达静态 XML children 的 ViewGroup。`AdapterView`/`RecyclerView` 一类由 adapter 管理 children 的容器不应把数据项写成 layout 子节点。后续 annotation processor 可以生成相同 contract；本地源码 View 的资源生成早于 JavaCompile，因此本轮使用显式 JSON，避免扫描未编译注解造成任务时序循环。

两种 AttributeSet 构造策略传入的是 `null`，自定义 XML 属性会在构造后直接调用 setter/field，因此不支持依赖真实 `AttributeSet`、`styleable`、theme 或默认 style 的初始化逻辑。自定义 View 类会进入 project class JAR；它引用的外部依赖不会被合并成 fat JAR，必须由宿主或父 ClassLoader 提供。

## 位图与 CDN lock

`pluginMode=true` 时，图片上传与 Gradle 构建严格分离。CI 根据 `assets-candidates.json` 上传内容寻址对象，
然后提交 lock：

```json
{
  "schema": 1,
  "assets": [
    {
      "name": "hero",
      "url": "https://cdn.example.com/x2c/<sha256>.png",
      "sha256": "<64 hex chars>",
      "mime": "image/png",
      "bytes": 173
    }
  ]
}
```

生成器验证 HTTPS、名称全集、SHA-256、MIME 和字节数。宿主通过
`dev.x2c.runtime.X2cImages.setLoader(ImageLoader)` 安装唯一图片加载器，插件使用
`X2cResources.loadImage`；callback-aware overload 接收 `ImageLoadListener`，可观察 start/success/failure/cancel。
插件只关心部分回调时应继承 `ImageLoadAdapter`。`ImageLoadListener` 不使用 Java 8 interface default method，
因为宿主 APK 与后发插件 DEX 会独立执行 desugar；Adapter 的宿主实现可避免遗漏回调在动态边界触发
`AbstractMethodError`。
plugin bitmap 属于插件已声明资源，始终按 lock 中的 CDN metadata 异步加载；宿主同名 drawable 不会覆盖它。
插件若要使用仅由宿主提供的本地 drawable，应使用 `X2cResources.getDrawable(context, name)` 同步读取，且该
名称不能同时由插件声明为 bitmap。
fixture 的无依赖 HTTP loader 会验证最终 HTTPS、HTTP/MIME、精确字节数、SHA-256、解码尺寸上限，支持取消、
同一 View 重绑和基于内容摘要的内存缓存。生产仍可替换为执行同等门禁的 Coil/Glide adapter。

`pluginMode=false` 不要求 asset lock，也不生成 `X2cImages` 或上传候选；原始位图保留在 AAR。生成 layout 的
`android:src` 和 Provider `getDrawable()` 使用宿主最终 `R2.drawable`/`Resources`，保留标准资源打包路径。

## ClassLoader

完整的 library + 动态宿主 app demo 见 [fixtures/README.md](fixtures/README.md)。宿主没有静态依赖
producer JAR，但静态依赖轻量的 `x2c-runtime` JAR。`X2C.init(context)` 在宿主 `Application` 中执行一次，
固定宿主 Context/ClassLoader；
`PluginClassLoader` 对业务及第三方类 plugin-first，找不到时回退宿主，对 Android/Java/X2C runtime 类
强制 parent-first，避免 runtime 单例、resource provider 接口和图片 SPI 被插件重复加载。宿主使用
`X2C.loadModule(context, pluginEntryClass)` 后，runtime 自动发现 bootstrap，并按 provider 的实际 ClassLoader 建立模块映射；
可以依次加载多个物理 JAR，每个 JAR 使用独立 `PluginClassLoader` 和唯一 `x2c.generatedPackage`。provider、
layout 名称和图片仍在 runtime 内部按生成 moduleName 隔离，业务无需读取或传递它；即使两个模块出现相同
synthetic layoutId，也能通过各自的 `X2cResources` 句柄共存。旧 int-only API 在 ID 有歧义时会明确失败，重复 moduleName 会在注册时
直接报错，避免后加载 JAR 静默覆盖先加载 JAR。
插件组件层由构建期 ASM 改写 Activity、普通 Service、显式 BroadcastReceiver、非导出 ContentProvider，
并生成 direct-constructor `ComponentRegistry`；同一 payload JAR 内可保留多层自定义 BaseActivity/BaseService，
transform 只替换继承链最底的 framework 锚点。宿主使用固定非导出 Manifest 容器，不声明具体插件组件，
也不替换 `AppComponentFactory`。Provider URI/ContentResolver 调用在构建期显式虚拟化，不支持的 caller identity
或 ProviderClient API 会 fail closed。服务端 DEX 安装使用 RSA 签名 descriptor、payload SHA-256、私有只读
文件和 versionCode 防降级。完整设计、API 边界与 Google Play 风险见
[docs/ACTIVITY_PLUGIN.md](docs/ACTIVITY_PLUGIN.md) 和
[docs/PLUGIN_COMPONENTS.md](docs/PLUGIN_COMPONENTS.md)。

## 验证

```bash
./scripts/verify.sh
# 同时验证 true/false 正向产物与错误组合 fail-closed
./scripts/verify-plugin-modes.sh
# AGP 3.5.4 到 8.13.1 代表版本矩阵
X2C_OFFLINE=true ./scripts/verify-agp-compatibility.sh
# 有连接的 Android 设备时，执行完整 Activity 路由与 Result/onNewIntent 验证
./scripts/verify-plugin-showcases.sh
```

fixture 的对外能力展厅与交互矩阵验证真实 values/layout/custom ViewGroup/shape/selector/JPEG lock 经由插件生成 class-only JAR 和 DEX JAR；图片矩阵覆盖三张插件 CDN 图片与两张宿主本地 JPG，并验证插件声明优先、宿主独有 drawable 兜底。consumer 不静态依赖 producer class，而是把两个 DEX JAR 作为独立动态 payload 加载，并验证宿主→插件、同插件、跨插件、Result、singleTop/onNewIntent、插件→宿主以及 BaseActivity 构造/attach/lifecycle `super` 链。normal fixture 同时验证插件源 JPEG 作为 AAR 本地 drawable。当前实测结果与边界见 [docs/FEASIBILITY.md](docs/FEASIBILITY.md)。
# XML2Java 开关

`x2cEnable`（也支持小写 `x2cenable`）控制是否生成 Java。配置了 X2C 模块参数而省略此开关时默认开启；没有任何 X2C 配置（包括空 `x2c {}`）时使用系统资源。

```kotlin
x2c {
    pluginMode.set(false) // 普通 AAR
    x2cEnable.set(false)  // true：原有 XML2Java；false：系统 Resources/LayoutInflater
}
```

关闭时不生成 R2、X2cModule、X2cLayouts 或 bootstrap；切换时自动清除该 variant 的旧生成源码。业务继续调用 `X2C.resources(this, MyActivity.class)` 和 `X2C.setContentView(this, "layout_name")`。系统路径保留 Activity 主题、原生 XML inflate 与 `<merge>` 行为，通过 `Resources.getIdentifier` 查找真实资源 ID。资源 shrink 开启时，须为按名称访问的资源配置 Android `tools:keep`。

CLI：`./scripts/build-x2c-artifact.sh --mode normal --x2c-enable false`，或 Gradle `-Px2c.pluginMode=false -Px2c.enable=false`。显式 DSL 设置优先于插件的 CLI 默认值；示例 producer 已接入 CLI Provider，支持直接切换。

资源为空的动态插件 JAR 必须保持 `pluginMode=true, x2cEnable=true`；`true/false` 组合会明确构建失败。未找到 bootstrap 的动态插件也会报错，不能被误识别为普通宿主模块。系统资源句柄应按 Activity 生命周期持有，以保留主题与配置。现有 `X2cQuantity` 表示语法类别，无法转换为 Android 的整数数量；系统模式的 plurals 请使用 Android `Resources.getQuantityString`。
