# X2C 整体架构与完整设计

> 文档状态：As-built architecture + production roadmap
>
> 基线版本：`0.3.0-SNAPSHOT`
>
> 更新日期：2026-09-16

本文描述当前仓库已经实现的资源转 class、双模式构建、动态 DEX JAR、安全安装、ClassLoader、Android 四大组件代理与示例验证架构。标记为“规划”的内容尚未实现，不能作为当前运行时承诺。

## 1. 设计目标

X2C 的核心目标不是复刻完整 Android resource table，而是在一个明确、可验证的能力边界内，将 Android library 转换为可独立加载的 class/DEX，并同时保留标准 AAR 集成能力。

主要目标：

- 将多个 `res/layout/*.xml` 编译为类型化 Java View 构建代码；
- 将受支持的 values、color 和 drawable 编译为 Java provider；
- plugin 模式最终只交付 DEX（`classes.dex`，超过 64K 方法时自动分包），不包含 `res/`、resource table、assets 或 Manifest；
- normal 模式生成标准 AAR，保留 Android 原生资源、Manifest merge 和组件创建语义；
- 动态插件通过标准 `DexClassLoader` 加载，不 Hook `ActivityThread`、`Instrumentation` 或隐藏字段；
- 构建期转换 Activity、Service、BroadcastReceiver、ContentProvider，并生成直接构造 registry；
- 平台/X2C runtime 父优先，普通业务类插件优先且在缺失时回退宿主 ClassLoader；
- 未支持的资源或组件语义在构建期明确失败，不生成静默降级代码；
- 支持 AGP 3.5.x–8.x 的同一套公共构建接线。

非目标：

- 不承诺对任意 Android XML、theme、styleable 或 resource qualifier 无损兼容；
- 不将动态 JAR 伪装成 PackageManager 已安装 APK；
- 不通过 ClassLoader 提供恶意代码安全沙箱；
- 当前不支持插件热卸载、同进程替换或进程死亡后的完整组件恢复；
- 当前不支持 AppCompat/Fragment/Material 完整继承与资源语义。

## 2. 架构总览

![X2C 总体架构](../diagram/x2c-architecture/overall-architecture.svg)

[查看 @2x PNG](../diagram/x2c-architecture/overall-architecture@2x.png)

系统由四个主要边界组成：

1. Android library 输入：业务 bytecode、XML/resources、Manifest、构建 DSL、asset lock 与自定义 View contract；
2. 构建期编译：资源 parser/model/generator、class/Manifest verifier、ASM 组件转换、确定性 JAR 与 D8；
3. 发布产物：plugin 模式 DEX JAR 或 normal 模式 AAR，以及可审计报告；
4. 宿主运行时：一次性 X2C 初始化、安全安装、ClassLoader、资源模块、组件 manager、Manifest 容器和宿主业务服务。

外部的插件目录服务和 CDN 负责版本选择、灰度及文件分发，但客户端仍负责最终的签名、摘要、ABI 和防降级校验。

## 3. 模块职责与依赖

### 3.1 构建期模块

| Module | 产物/Plugin ID | 职责 |
|---|---|---|
| `x2c-gradle-plugin` | `dev.x2c.codegen` | 注册 variant 任务、资源转 Java、generated source 接线、确定性 class JAR、D8 JAR |
| `x2c-gradle-plugin/activity-compiler` | Java library | ASM 组件继承链与 callsite 转换、compileOnly base 选择、direct registry 生成 |
| `x2c-gradle-plugin/activity-gradle-plugin` | `dev.x2c.activity-plugin` | 将组件转换插入 `codegen.jar` 与 D8 之间，采集 runtime/compileOnly 依赖 |

构建插件生产 class major 52 的 Java 8 bytecode。生产代码只使用 AGP 3.5.x 到 8.x 共同存在的 legacy public Variant API，避免在旧 AGP 中加载新 API class 时发生 `NoClassDefFoundError`。

### 3.2 宿主运行时模块

| Module | 宿主归属 | 职责 |
|---|---|---|
| `x2c-runtime` | 唯一 `implementation` | `X2C` 初始化与模块注册、`X2cResources`、图片 SPI、`X2cRouter`、`PluginClassLoader`；依赖 `x2c-plugin-api` |
| `x2c-plugin-api` | 宿主持有；插件/业务 base 使用 `compileOnly` | 四类组件 annotation、metadata、launchMode 和 registry contract |
| `x2c-plugin-base` | 宿主 `implementation` | 四类插件 delegate 公共根；禁止打入插件 payload |
| `x2c-plugin-loader` | 宿主 `implementation` | descriptor、RSA 验签、SHA-256、防降级、私有文件安装与 ClassLoader 创建 |
| `x2c-plugin-runtime` | 宿主 `implementation` | 四大组件 manager、PluginContext、宿主 Manifest 容器、Intent 路由，以及 `X2cRouter` 打开下发插件的实现 |

### 3.3 Fixture 模块

| Module | 用途 |
|---|---|
| `fixtures/business-base` | 同一业务 BaseActivity 在宿主保持 `Activity` 根、在插件复制后转换为 `PluginActivity`；analytics 验证宿主 fallback |
| `fixtures/producer` | 完整 layout/resources/image 示例，也支持 plugin/normal 双模式构建 |
| `fixtures/producer-secondary` | 四种 Activity launchMode 与 Service/Receiver/Provider 示例；随载荷下发的 JNI so 探针（预编译产物由 `scripts/build-fixture-native.sh` 重建） |
| `fixtures/consumer` | 两个独立 PluginClassLoader、签名安装、组件路由与跨插件测试宿主 |
| `fixtures/normal-library` | 标准 AAR 基线 |

## 4. 双模式构建

![X2C 双模式构建流程](../diagram/x2c-architecture/build-flow.svg)

[查看 @2x PNG](../diagram/x2c-architecture/build-flow@2x.png)

统一任务入口为：

```bash
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=true
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=false
```

或者使用带产物结构校验的 wrapper：

```bash
./scripts/build-x2c-artifact.sh --module :library --mode plugin --variant release
./scripts/build-x2c-artifact.sh --module :library --mode normal --variant release
```

### 4.1 共同输入

每个 variant 的输入包括：

- variant source sets 中的资源目录；
- library Manifest；
- Java/Kotlin/Scala 编译输出；
- `x2c.pluginMode`、`pluginId`、`generatedPackage` 和 `minApi`；
- 可选 `x2c-assets.lock.json`；
- 可选 `x2c-custom-views.json`；
- runtime 依赖与 compileOnly 业务 BaseActivity 输入。

`x2cGenerate<Variant>` 输出到 `build/generated/java/x2cGenerate<Variant>/`，并通过 `registerJavaGeneratingTask`、`JavaCompile.source` 和 `dependsOn` 同时接入 IDE model 与真实编译边。

### 4.2 pluginMode=true

plugin 模式执行严格资源编译：

```text
resource scan
  → secure XML parse
  → typed resource model
  → reference/cycle/duplicate validation
  → Java source generation
  → JavaCompile
  → class/Manifest contract verification
  → deterministic codegen.jar
  → ASM component transform
  → activity-plugin.jar
  → D8
  → native library 收集与 ELF 校验（jniLibs / x2c.nativeLibraryDirectories）
  → codegen-dex.jar
```

最终 `codegen-dex.jar` 包含 `classes.dex`（超过 64K 方法时另有 `classes2.dex` 等），以及可选的 `lib/<abi>/lib*.so`（见 6.5）。它不能包含：

- `res/` 或 `resources.arsc`；
- Android Manifest；
- bitmap 原文件；
- Java resources 或 assets；
- `android.R` 之外的业务 `R/R$*`；
- 宿主 X2C runtime/API/base/loader 的副本。

### 4.3 pluginMode=false

normal 模式保留 AGP/AAPT2 资源流水线：

- X2C 仍为受支持的 layout 生成 Java factory；
- resource ID 来自宿主最终 resource table；
- bitmap 保留在 AAR 并通过宿主 `Resources` 读取；
- style/styleable 等 X2C 不建模的声明保留给 AAPT2；
- Manifest 正常 merge，组件由 Android framework 原生创建；
- 不执行组件 superclass transform，不允许输出脱离 resource table 的动态 JAR。

### 4.4 产物定义

| Artifact | 内容 | 角色 |
|---|---|---|
| `codegen.jar` | JVM `.class` | 构建中间物、静态审计和 D8 输入 |
| `activity-plugin.jar` | 已完成组件转换的 JVM `.class` | 最终 D8 输入、组件审计边界 |
| `codegen-dex.jar` | DEX 文件与可选的 `lib/<abi>/lib*.so` | Android 动态加载发布物 |
| `*.aar` | class、res、Manifest 和资源表 | normal 模式标准 Android library |
| `report.json` | 资源模式、符号、布局、asset 等 | 构建审计 |
| `activities.json` | 组件、依赖闭包、ownership、digest | 组件审计和 descriptor 输入 |
| `resource-references.json` | 代码与布局依赖的宿主资源及使用位置、疑似拼写错误、无法静态检查的查找数量 | 宿主资源契约审计 |
| `native-libs.json` | 每个 so 的 ABI、大小、SHA-256、段对齐和 `DT_NEEDED` | native 审计 |

### 4.5 确定性与配置缓存

- JAR entry 固定排序、固定 timestamp；
- 输入和输出通过 Gradle Property/File API 声明；
- task action 不访问 `Task.project`；
- `pluginMode` 是 task input，切换不依赖手工删除 generated 目录；
- `x2cBuild<Variant>` 在配置期选择 DEX JAR 或 AAR 依赖边；
- 当前已验证 configuration cache 存储与复用。

## 5. 资源编译器设计

### 5.1 分层

| 层 | 核心类 | 规则 |
|---|---|---|
| orchestration | `ResourceCompilationEngine` | 只控制扫描、解析、校验、生成、报告顺序 |
| discovery/model | `ResourceScanner`、`ResourceModel`、`ResourceSymbols`、`SyntheticIdAllocator` | 确定性输入、符号全集与稳定 ID |
| parser | `ValuesResourceParser`、`ColorResourceParser`、`DrawableResourceParser`、`LayoutResourceParser` | XML 到 model，不直接生成源码 |
| registry | `FrameworkViewRegistry`、`CustomViewRegistry`、`HostResourceDependencies` | View、属性、构造器、LayoutParams 与推断宿主资源 contract 单一事实源 |
| generator | `*SourceGenerator`、`LayoutEmitter` | model 到 Java，不重新读取 XML |
| infrastructure | `XmlSupport`、`ResourceValueParser`、`JavaExpressions`、`FileSupport` | 安全 XML、typed value、Java 表达式与摘要 |
| report/lock | `CompilationReportWriter`、`AssetLockVerifier` | 报告与不可变 bitmap metadata 边界 |

新增资源类型时必须先扩展 model，再独立扩展 parser 和 generator；parser 不写 Java，generator 不读 XML。

### 5.2 Generated 类型

生成包中包含实现细节类型，例如：

- `R2`：完整受支持资源 namespace；
- `X2cLayouts`：每个 layout 对应独立 factory；
- `X2cValues`、`X2cColors`、`X2cDrawables`、`X2cImages`；
- `X2cResourceProviderImpl`；
- `X2cModule`：模块内一次性初始化和注册；
- `<android namespace>.x2c.X2cModuleBootstrap`：业务 anchor 自动发现入口。

业务代码不应直接依赖 generated 实现类。推荐入口：

```java
X2cResources resources = X2C.resources(MyActivity.class);
resources.setContentView(this, "activity_login");
TextView title = resources.requireView(root, "title", TextView.class);
```

### 5.3 R2 与资源 ID

| 模式 | R2 语义 | 约束 |
|---|---|---|
| plugin | `public static final int` synthetic ID；View ID 为 `0x70xxxxxx` | 可用于 View ID、keyed tag 和布局关系；与宿主 resource table 无关，不能传给宿主 `Resources` |
| normal | `R2.<type>.<name>(context)` 无状态查询 facade | Provider 按名称解析真实宿主 ID 并缓存；不能用于 `switch case`/annotation |

项目不再生成重复的 `X2cIds`，也没有 `R2.init()`。模块 Provider 是 normal ID 解析的唯一入口。

plugin generated module 会额外创建宿主 runtime 所有的 plugin-first wrapper。wrapper 先通过 generated
Provider 的白名单判断资源是否由插件声明：命中即读取插件 generated class/CDN，未命中的受支持 value/
drawable 才查询宿主 `Resources`。宿主 `getIdentifier` 的成功与失败结果会缓存，值本身不缓存，因而仍会
响应 locale、night mode、density 等配置变化。插件 `id/layout` 只允许 synthetic R2，不回退宿主；已声明
资源的 identifier 也保持 synthetic，只有插件未声明的受支持宿主资源返回真实宿主 ID。动态 feature 安装后
可调用 `X2C.invalidatePluginResourceCaches()` 清除名称查询缓存。

宿主兜底接受插件业务经 `X2cResources` 发起的显式名称查询。plugin mode 的 layout XML 会把本地不存在的
string/color/bool/integer/dimen/drawable 自动记录为宿主依赖；`report.json.inferredHostResources` 是生成代码
实际使用的精确合同。模块初始化会先解析全部依赖，全部存在后才发布 provider/layout。normal mode 不启用推断，
generated drawable 也必须完全在插件资源模型内闭合。

### 5.4 多 layout 与 inflate

所有 `res/layout/*.xml` 分别生成 factory，并注册到对应 module。运行时提供：

- `X2cResources.setContentView(Activity, layoutName)`；
- `getView(Context, layoutName)`；
- `inflate(Context, layoutName, parent)`；
- `inflate(Context, layoutName, parent, attachToRoot)`：返回值与 `LayoutInflater` 一致，挂载时返回父容器，否则返回新建根 View。

本地 `<include layout="@layout/name">` 在编译期展开并检测循环。规则与 `LayoutInflater` 对齐：include 的
`id`/`visibility` 覆盖根 View；只有同时给出 width/height 时才整组采用 include-site LayoutParams，否则
整组保留被包含根节点参数；普通 View 属性不会被 include 覆盖。所有 include-site 属性仍会按 included
root 和真实 parent contract 校验，未知属性、错误 namespace 和拼写错误会在构建期失败。`<merge>` 仍只由关闭代码生成后的原生
LayoutInflater 路径支持。

新生成模块使用 `ParentAwareLayoutFactory`，`inflate(..., parent, ...)` 会按真实 parent 创建根
LayoutParams；framework 容器矩阵和 `customViewsFile` 中声明的 container contract 均可参与分派，根节点的
margin、gravity、weight、RelativeLayout/GridLayout 规则及自定义 `app:layout_*` 都会保留。旧生成模块仍只
实现 `LayoutFactory.create(Context)`，runtime 会自动走兼容路径，不要求历史插件重新打包。未知自定义 parent
在只有 width/height 时退回通用 LayoutParams；存在父专属属性时退回 `MarginLayoutParams`（保留宽高与
margin，由 parent 的 `generateLayoutParams` 转换），并上报 `x2c.layout.params` / `LAYOUT_PARAMS_FALLBACK`
提示声明 container contract，而不是让 RecyclerView item 等常见场景在 inflate 时崩溃。generated `X2C.setContentView()` 会把 Activity 的真实 `android.R.id.content` 作为
parent，并使用生成出的 LayoutParams 调用两参数 `Activity.setContentView`；因此 Activity 根节点的 margin 与
gravity 同样按 `FrameLayout.LayoutParams` 生效。system resources 路径继续交给 Android 原生 inflate。

生成器遵循 Android inflate 的关键结构顺序：

```text
构造当前节点
  → 应用普通属性
  → 创建父容器要求的 LayoutParams
  → 递归创建并 attach children
  → 调用 children-finished hook
  → attach 到外层 parent
```

### 5.5 View/ViewGroup 支持

framework 静态 child 容器包括：

- `LinearLayout`、`FrameLayout`、`RelativeLayout`；
- `GridLayout`、`TableLayout/TableRow`、`RadioGroup`；
- `ScrollView`、`HorizontalScrollView`；
- ViewAnimator 家族；
- `Toolbar`、`ActionMenuView` 及常见 framework 复合容器。

生成真实的 Linear/Frame/Relative/Grid/Table/Radio/Toolbar LayoutParams，包括 Relative rules、Grid spec、TableRow column/span 等。

`ListView`、`GridView`、`Spinner` 等 AdapterView 的 child 由 adapter 管理，因此作为 XML 静态父节点会构建失败。

通用 View 属性覆盖：

- ID、宽高、weight、gravity、margin、padding；
- background/tint/foreground；
- visibility、enabled、click/focus/state；
- content description、tag、tooltip、transition；
- alpha、elevation、rotation、scale、translation、min size；
- layout direction、over-scroll 和常用 accessibility 属性；
- TextView/ImageView/CompoundButton/ProgressBar/SeekBar/RatingBar 常用 typed setter；TextView 覆盖
  compound drawable 和 drawable padding。

### 5.6 自定义 View contract

自定义 View 使用静态 JSON contract，而不是运行时反射猜测：

- 构造策略：`CONTEXT`、`CONTEXT_ATTRS`、`CONTEXT_ATTRS_DEF_STYLE`；
- `<view class="...">` 和全限定 tag；
- 可选 `frameworkBase` 复用已支持 framework View 的公共属性校验和 setter，同时仍构造原自定义类；
- 属性通过类型化 setter 或 public field；
- ViewGroup 可声明 container、自定义 LayoutParams、静态 factory；
- 支持 `MarginLayoutParams`、父专属 `layout_*` setter/field；
- 支持 public children-finished hook。

`CONTEXT_ATTRS` 当前传入 `(context, null)`，三参数构造传入 `(context, null, 0)`；它只选择构造函数，不能模拟真实 `AttributeSet`、theme 或 styleable 解析。

### 5.7 Values / color / drawable

当前 plugin 子集：

- values：string、literal color、bool、integer、dimen、fraction、string/integer/typed array、plurals 数据、`item type=id`；
- `res/color` selector：状态集合、alpha、default-last；
- shape：rectangle/oval/line/ring、solid/gradient/corners/stroke/size/padding；
- composition：selector、layer-list、inset、clip、scale、rotate、level-list；
- drawable 引用执行未知引用、循环依赖和异步 bitmap 混用检查。

View 级 `style=`/`textAppearance` 由 `StyleInliner` 在构建期展开（插件 style 链、仅 `android:` 属性，显式属性 >
style > textAppearance），`?android:attr/` 生成 `X2cThemeAttributes` 运行时主题解析，`<ripple>` 用公开
`RippleDrawable` 构造。当前 plugin 模式明确拒绝插件自带的 qualifier、Activity theme、styleable/自定义 `?attr`、
继承系统/AppCompat/宿主的 style、vector、nine-patch、animated drawable、`<merge>`、Data/View Binding 和 AAPT2 overlay。插件业务可通过 `X2cResources` 按名称查询插件资源，或在插件未声明同名资源时查询受支持的宿主 value/drawable；这不等价于完整 Android resource overlay。Activity 的 `themeKey` 只选择宿主预埋真实 style，不会把插件 style XML 编译成 class。

### 5.8 图片模型

plugin 模式：

```text
本地 bitmap 候选
  → 独立上传流程
  → 不可变 asset lock（HTTPS URL / MIME / bytes / SHA-256 / dimensions）
  → Java ImageAsset metadata
  → 宿主 ImageLoader 异步加载 CDN
```

Gradle 插件只消费 lock，不读取上传凭据、不主动访问网络。最终 JAR 不含图片原文件。插件声明的 bitmap
始终优先并使用 CDN，不允许被宿主同名 drawable 静默替换；插件未声明的宿主 drawable 可通过
`X2cResources.getDrawable(context, name)` 同步读取。

normal 模式保留 bitmap，由宿主 `Resources` 同步解析为 Drawable。双模式自定义 View 可以为同名 setter 分别提供 `ImageAsset` 和 `Drawable` overload。

`X2cImages` 记录每个 ImageView 最近一次请求以便取消和重绑。请求槽由 View 自身持有（注册为 attach-state
listener），静态索引的 key 和 value 都是弱引用，因此一个永远不回调完成的请求也不会让 ImageView 及其 Activity
常驻内存；宿主 loader 返回的匿名 request 在 View 存活期间仍可被取消。终态回调（success/failure/cancelled）
会释放请求槽，旧请求晚到的回调不会误释放新请求。detach 不视为取消信号。

## 6. 动态插件运行时

![X2C 插件安装与运行时序列](../diagram/x2c-architecture/runtime-sequence.svg)

[查看 @2x PNG](../diagram/x2c-architecture/runtime-sequence@2x.png)

### 6.1 进程初始化

宿主在真实 `Application.onCreate` 或加固 SDK 确认环境准备完成后调用一次：

```java
X2C.init(
        this,
        PluginHostConfig.builder()
                .defaultActivityTheme(R.style.HostPluginDefault)
                .activityTheme("commerce.detail.light.v1", R.style.HostPluginCommerceDetail)
                .activityTheme("commerce.dialog.v1", R.style.HostNativeTranslucentDialog)
                .build());
```

`X2C.init` 同时发布基础宿主状态和不可变的 Activity 主题表。直接 ID 会校验为真实 style；名称只在
首次初始化时通过宿主 package 的 `Resources.getIdentifier` 解析一次。插件 metadata 只携带稳定
`themeKey` 与 `windowProfile`。主题表初始化时将 Style 分类为 Opaque/Translucent；组件安装时验证 Style
分类与 Activity 声明一致；启动时按 `windowProfile + launchMode + slot` 选择 Manifest 容器，并在 delegate
`onCreate` 前应用对应宿主主题。宿主原生 Style 可直接注册，不要求继承 X2C Style。`X2C` 保存
application Context、宿主 package name 和宿主 ClassLoader，并通过 volatile 快路径与同步锁保证只发布一次。
loader、generated module、组件或资源访问只调用 `requireInitialized`，不会重复绑定 Context。normal AAR
模式不启用组件主题协议，仍单独调用 `X2C.init(...)`。

| Activity 创建模式 | 主题来源 | 明确不生效的来源 |
|---|---|---|
| normal AAR 原生组件 | 合并后 Manifest 的 Activity `android:theme`；缺省时继承 application theme | `@X2cPluginActivity.themeKey` |
| 动态插件 delegate | `themeKey` -> 宿主不可变 `PluginHostConfig`；`windowProfile` -> 固定 Manifest 容器 | 插件 Manifest Activity/theme |

一个宿主同时承载两种模式时也不会交叉覆盖：宿主可以为动态插件初始化主题表，但原生 normal Activity
仍由 Android framework 按最终 merged Manifest 选择主题。

### 6.2 Descriptor 与安全安装

当前 descriptor 是固定七行 canonical UTF-8：

```text
x2c-plugin-v2
pluginId
versionCode
versionName
runtimeAbiVersion
dependencyClosureSha256
payloadSha256
```

安装顺序：

1. 使用内置 publisher public key 验证 `SHA256withRSA` 签名；
2. 检查组件 runtime ABI 完全一致；
3. 拒绝低于已接受版本的 downgrade；
4. 拒绝相同 versionCode 对应不同 payload digest；
5. 在应用私有目录创建临时文件；
6. 写入任何动态代码前先将文件标记只读；
7. 流式写入、同步计算 SHA-256、`fsync`；
8. 摘要一致后原子 rename 为正式 payload；
9. 载荷带 `lib/` 时，把当前进程 ABI 的 so 解压到同一版本目录（同样先只读再写）；没有可用 ABI 则删除
   载荷并拒绝安装；
10. 持久化最高已接受版本和 digest。

任一异常会删除临时文件并拒绝安装。安装器使用进程级锁串行化版本检查、文件替换和持久化。

### 6.3 ClassLoader 策略

`PluginClassLoader` 以宿主 ClassLoader 为 parent，但对业务类使用 plugin-first：

```text
loadClass(name)
  → 已加载缓存
  → 平台或 X2C runtime 包？
       是：parent-first
       否：findClass(plugin)
              → 命中：插件副本
              → miss：hostClassLoader.loadClass(name)
```

固定 parent-first 范围：

- Java/Android/Dalvik/XML 平台包；
- `dev.x2c.runtime.*`；
- `dev.x2c.plugin.api.*`；
- `dev.x2c.plugin.base.*`；
- `dev.x2c.plugin.runtime.*`；
- `dev.x2c.plugin.loader.*`。

普通业务类无需 `X2cHostApi`、注册或加载白名单。若同名业务 class 明确进入插件，插件副本优先；若插件不存在该 class，则自然使用宿主副本。

ClassLoader 只解决代码可见性和类型身份，不是权限沙箱。插件与宿主在同一 UID/进程中。

### 6.4 模块发现与注册

业务通过 anchor class 获取资源：

```java
X2cResources resources = X2C.resources(PluginActivityClass.class);
```

首次访问时：

1. 根据业务 class 包路径逐级定位 `<namespace>.x2c.X2cModuleBootstrap`；
2. 强制 bootstrap 和业务 anchor 来自同一个 ClassLoader；
3. 调用 generated `X2cModule.init(Context)`；
4. 注册 provider、layouts 和 images；
5. 缓存 anchor class 到 module name 的映射。

后续同 anchor 访问命中缓存。每个已加载 JAR 必须具有唯一 `generatedPackage/moduleName`，重复名称直接失败。

当前反射边界是“一次 bootstrap reflection”，不是任意业务组件热路径反射。

### 6.5 Native 库

Android 只能从文件加载 so，因此 so 不做任何内存化或编码处理，而是作为签名载荷的普通条目下发：

```text
codegen-dex.jar
  classes.dex
  lib/arm64-v8a/libcodec.so        ← payload SHA-256 与 RSA 签名覆盖整个 JAR
  lib/armeabi-v7a/libcodec.so

files/x2c-plugins/<pluginId>/<versionCode>-<versionName>/
  payload.dex.jar
  lib/<进程 ABI>/libcodec.so       ← 安装时解压，只读
```

- **ABI 选择**：`NativeAbis.ofProcess()` 按进程位数取 `Build.SUPPORTED_*_BIT_ABIS`，宿主自身的主 ABI
  优先。取的是进程 ABI 而不是设备 ABI：只带 32 位 so 的宿主在 64 位设备上是 32 位进程。
- **信任锚是载荷摘要**：`lib/` 目录不单独签名。每次打开插件，在校验载荷 SHA-256 之后把已解压文件与
  载荷条目逐字节比对；缺失、可写或内容不同的文件从载荷重新解压，载荷未列出的文件被删除。
- **加载路径**：解压目录作为 `PluginClassLoader` 的 `librarySearchPath`。插件类调用
  `System.loadLibrary` 时由该 ClassLoader 的 `findLibrary` 解析，so 进入该 ClassLoader 自己的链接
  命名空间；同目录的依赖 so 由 linker 通过 `DT_NEEDED` 解析。宿主 APK 的 so 对它不可见。
- **只读**：解压文件与 DEX 一样在写入前即设为只读，满足 Android 17（targetSdk 37）对 native 动态加载
  文件必须只读的要求。
- **条目白名单**：只接受 `lib/<abi>/lib*.so`，其余 `lib/` 条目（子目录、`..`、非 so 文件）使安装失败，
  解压不会写出库目录之外。
- **生命周期**：so 随 ClassLoader 存活，不卸载、不热替换；新版本与 DEX 一样在下次冷启动生效。

构建期由 `NativeLibraryVerifier` 保证进入载荷的 so 在目标 ABI 上可加载（ELF 架构、16 KB 段对齐、
`DT_NEEDED` 只指向同载荷 so 或 NDK 公开系统库），并拒绝“有 native 方法却没有 so”的载荷。

## 7. Android 组件插件化

### 7.1 构建期转换

业务源码仍可使用 framework 类型和正常 annotation：

- `@X2cPluginActivity`；
- `@X2cPluginService`；
- `@X2cPluginReceiver`；
- `@X2cPluginProvider`。

组件入口必须为 public、非抽象并具有 public 无参构造。编译器：

- 解析完整组件继承链；
- 将最底层 framework 根替换为插件 delegate 根；
- 改写已知 final API、ContentResolver 和组件路由 callsite；
- 生成固定类名的 `ComponentRegistry`；
- registry 内使用 switch 和直接 `new` 构造组件；
- 输出组件 metadata 和 dependency closure digest。

宿主安装时只对固定 registry class 做一次 bootstrap reflection；Activity/Service/Receiver/Provider 的逐实例创建不使用反射。

### 7.2 BaseActivity 与宿主依赖

同一业务 BaseActivity 的双身份：

```text
宿主：BusinessBaseActivity → android.app.Activity
插件：BusinessBaseActivity(plugin copy) → PluginActivity
```

插件以 `compileOnly(project(":business-base"))` 编译，并在需要转换的 Activity 根标注 `@X2cPluginBase`。编译器只复制：

- 被插件 Activity 真实继承的标注 base；
- Activity 父类链；
- 必须与 base 同 ClassLoader 的 nest/内部类；
- `include={...}` 明确指定的插件私有实现及其同 artifact 闭包。

字段、埋点、账户、网络等普通依赖不会自动进入 payload。插件 ClassLoader miss 后从宿主加载它们。因此：

- BaseActivity 的构造、字段初始化和 `super` 生命周期逻辑都会执行；
- BaseActivity 本身是插件私有 identity/static state；
- 未复制的宿主服务是全进程共享 identity/static state；
- 跨 ClassLoader 的类和成员必须可访问并保持二进制兼容。

这与 Shadow 的关键做法一致：转换插件侧 BaseActivity 副本，而不是修改宿主已经加载且仍以原生 Activity 为根的 class。

### 7.3 Activity

宿主 Manifest 为 `OPAQUE`、`TRANSLUCENT` 两种 Window Profile，各分“默认”和“声明 configChanges”
两组，每组四种 launchMode 各八个非导出容器，共 128 个。声明 `configChanges` 的插件 Activity 在
配置变化时收到 `onConfigurationChanged` 而不重建，未声明的变化由容器 `recreate()`。当前支持：

- standard、singleTop、singleTask、singleInstance；
- 构造、attach、完整常用生命周期和 Window/content bridge；
- 同插件、跨插件与插件到宿主导航；
- `startActivityForResult`/result；
- `onNewIntent`；
- slot 稳定分配、池满时回收/共享/降级（见 ACTIVITY_PLUGIN），以及 pluginId/component metadata 校验。

系统创建的永远是 Manifest 中的宿主容器，generated registry 直接构造逻辑插件 Activity，并由 runtime 转发生命周期。

### 7.4 Service

当前支持同进程普通 Service：

- start/stop、`stopSelf/stopSelfResult`；
- bind/unbind/rebind；
- `onCreate/onStartCommand/onTaskRemoved/onDestroy`；
- configuration/memory callbacks；
- 虚拟插件 ComponentName；
- 八个进程级 Service slot（限制同时使用数，空闲回收）；
- 同 JAR 多层 BaseService 与 attachBaseContext。

只支持 `START_NOT_STICKY`：插件返回其他值时容器仍按 `START_NOT_STICKY` 返回并上报 `UNSUPPORTED_COMPONENT_API`。Sticky/Redeliver、特殊 framework Service、独立 process、permission 身份和任意 foregroundServiceType 不属于当前通用代理协议。

### 7.5 BroadcastReceiver

当前支持：

- 指向已安装插件 Receiver 的显式广播；
- normal/ordered broadcast；
- result code/data/extras、abort/clear；
- `goAsync()`；
- 每次广播由 generated registry 创建新实例。

不支持动态插件未加载时被系统 action 冷启动、动态 manifest intent-filter、exported receiver 或跨应用 permission 等价语义。

### 7.6 ContentProvider

每个插件 Provider 使用虚拟 authority，对外路由为：

```text
content://<applicationId>.x2c.plugin.provider/<pluginId>/<virtualAuthority>/...
```

插件业务继续使用原始 URI。构建器将支持的 ContentResolver callsite 改写为 `PluginContentResolver`，运行时只转换已安装插件 authority，其他 URI 原样委托系统 resolver。

当前覆盖 query/insert/update/delete、bulkInsert、type/stream types、call、applyBatch、canonicalize、refresh、observer、stream/file/asset descriptor、thumbnail 和 memory/configuration callbacks。

宿主代理 Provider 固定 `exported=false`、`grantUriPermissions=false` 且同进程。不支持跨应用、真实 permission/pathPermission、ContentProviderClient、calling identity、FileProvider XML paths、DocumentsProvider 或系统专用 Provider。

### 7.7 安装一致性

`PluginComponentManager.loadAndInstall` 在主线程原子安装四类 registry。Provider 在安装期执行 attach/onCreate；任一 metadata、ClassLoader、authority 或构造校验失败会回滚本次已完成步骤。

每个 `pluginId` 在进程内只允许安装一次，Provider virtual authority 在所有插件间必须全局唯一。当前禁止热卸载和同进程替换；升级在新进程启动时激活。

## 8. Normal AAR 运行时

normal library 由 application ClassLoader 正常加载：

1. 宿主 Application 一次调用 `X2C.init`；
2. Android framework 根据合并后的 Manifest 原生创建组件；
3. 业务以 anchor class 自动发现 module；
4. generated Provider 首次通过 `Resources.getIdentifier` 解析真实 ID；
5. ID 与资源值按模块缓存；
6. X2C layout factory 创建 View，本地 drawable 继续来自宿主 Resources。

normal 模式不使用 SignedPluginInstaller、PluginClassLoader、组件 manager 或 Manifest slot。

## 9. 多插件与隔离模型

多个 JAR 可以依次加载，前提是：

- 每个插件具有唯一 `pluginId`；
- 每个插件具有唯一 `generatedPackage/moduleName`；
- 每个插件使用独立 PluginClassLoader；
- 每个 Provider virtual authority 全局唯一；
- `singleTask`/`singleInstance` Activity 与 Service 数量不超过对应 slot 上限；
- 宿主持有唯一 X2C runtime/API/base/loader。

固定类名 `dev.x2c.generated.plugin.ComponentRegistry` 可以在多个插件共存，因为 class identity 是 `(FQCN, defining ClassLoader)`。

插件私有 class 和静态状态按 ClassLoader 隔离。通过 host fallback 加载的业务门面、analytics/account/network 等由宿主 ClassLoader 唯一持有并在插件间共享。

## 10. 宿主门面、Keep 与版本兼容

建议插件业务只依赖稳定宿主门面：

```text
Plugin → HostFacade / HostServices → host internal implementation
```

这是一项业务 ABI 规范，不是 ClassLoader 白名单。插件技术上仍能访问其他宿主 public class。

门面设计建议：

- API 只新增，不删除、不修改已有方法描述符；
- 参数使用基础类型、Bundle、稳定 DTO 或父加载器共享接口；
- 不暴露宿主内部实现类；
- 提供 `apiVersion` 和 capability 查询；
- 插件声明最低/最高宿主或 facade API 版本；
- 服务端过滤后，客户端安装前再次校验。

R8 无法看到服务端后发插件的引用。只配置 `-dontobfuscate` 不能防止 shrink，必须 keep 插件依赖的类和成员。
`x2c-plugin-runtime` AAR 自带 consumer rules，保留 X2C runtime/API/base 的动态二进制协议；插件直接调用的
宿主业务类不在 SDK 的控制范围内，仍由宿主提供 keep。第一阶段可以全量 keep 宿主以降低集成风险，稳定后
应收敛到 facade/DTO 包的精确 keep。

## 11. 安全模型

### 11.1 当前已经实现

- canonical descriptor；
- RSA publisher signature；
- payload SHA-256；
- runtime ABI equality；
- downgrade 和 versionCode 内容复用保护；
- app-private、预先只读、fsync、atomic rename；
- native so 随载荷签名下发，按进程 ABI 解压为只读文件，每次加载前与已校验载荷比对；
- pluginId/authority/classloader/metadata 严格校验；
- runtime/API/base 包 parent-first 且禁止进入 payload；
- 宿主组件容器非导出；
- 未支持能力构建期 fail closed。

### 11.2 当前不提供的能力

ClassLoader 不是安全沙箱。插件与宿主同 UID/进程，可以使用宿主权限、文件、数据库、网络和 public 代码。数字签名证明“来自受信发布者”，并不证明签名内容没有业务漏洞。

### 11.3 加密发布规划

加密尚未实现。推荐作为签名之外的 defense-in-depth：

```text
DEX JAR
  → 每版本随机 AES-256-GCM 内容密钥
  → descriptor 记录 nonce/keyId/密文摘要/明文摘要/兼容范围
  → 离线私钥签名 canonical metadata
  → CDN
```

客户端应先验签和校验版本，再通过服务端授权取得使用 Android Keystore 包装的内容密钥，执行 GCM 解密和明文摘要校验。硬编码全局 AES key 只能提高逆向成本，不能提供可靠密钥安全。

插件最终执行时仍会在内存或应用私有存储出现明文，Root/Frida/内存 dump 无法由本方案绝对阻止。

## 12. 并发、生命周期与恢复

当前并发约束：

- `X2C.init` 使用 volatile publication 和全局锁；
- module/provider/layout registry 在锁内校验唯一性；
- ClassLoader/anchor 缓存使用弱引用，避免长期持有无效 loader；
- installer 使用单一进程锁串行化版本与文件事务；
- 组件安装要求主线程；
- 图片加载通过宿主异步 ImageLoader SPI，并负责取消、重绑和回调。跨动态 DEX 的部分回调继承宿主
  `ImageLoadAdapter`；listener contract 不依赖 Java 8 interface default method，避免宿主与插件独立 desugar
  后出现缺失方法桥。

当前未完成的进程恢复是指：系统在插件 Activity 位于最近任务栈时杀死宿主进程，之后直接恢复宿主占坑 Activity。此时内存中的 ClassLoader、plugin registry 和 route 已丢失。

生产化恢复协议至少需要持久化并重建：

- pluginId、已接受版本、payload 路径和 digest；
- container slot 到逻辑组件的路由；
- 组件 registry 和 X2C module；
- Intent/Bundle 的插件 ClassLoader；
- Activity saved state、Service startId/route 等可恢复状态。

在该协议完成前，应避免宣称透明进程死亡恢复；sticky Service 已明确 fail closed。

## 13. Fail-closed 边界

### 13.1 构建期失败

- 未知资源类型、qualifier、重复 overlay、引用循环；
- 未声明 ID、未知 View/tag/attribute、非法 enum/value；
- 插件代码写死的控件 id、布局、复数、图片名不存在，或宿主资源名不在任一 `x2c.hostResourceFiles` 中；
- plugin bitmap 缺少不可变 asset lock；
- `R/R$*`、TypedArray/styleable、动态资源 API 泄漏；
- 不安全 Manifest、资源 AAR、依赖 AAR 自带的 assets/JNI/Java resources；
- 插件 so 的 ABI 目录或 ELF 架构不符、64 位 so 未按 16 KB 对齐、依赖了未打包的非系统库；
  声明了 native 方法却没有打包任何 so；
- AndroidX/AppCompat/Material 或不能闭合的组件继承链；
- 插件 Activity 调用 Activity API 代理表之外的方法，或重写容器不转发的回调；
- 插件依赖宿主接口的 Java 8 default/static 方法（继承未实现的 default、为其写 lambda、调用 static 或
  `Interface.super`）：宿主与插件分别脱糖，宿主 minSdk < 24 时必然运行期失败；
- 重复 class、伪造/打包宿主 runtime；
- 组件非 public/abstract/无 public 无参构造；
- `singleTask`/`singleInstance`、Service 超出容器 slot 上限，或 Provider authority 冲突。

### 13.2 安装期失败

- descriptor 非 canonical 或字段非法；
- publisher signature、payload digest、runtime ABI 不匹配；
- downgrade 或相同 versionCode 不同内容；
- app-private 目录/只读/fsync/rename 失败；
- 载荷的 so 没有当前进程可加载的 ABI，或 `lib/` 下存在非 `lib/<abi>/lib*.so` 条目；
- registry metadata、ClassLoader 或 authority 不一致；
- 同进程重复 pluginId。

### 13.3 运行期失败

- 插件引用的宿主 class/member 不存在；
- 宿主混淆/裁剪破坏动态 ABI；
- 调用当前协议不支持的系统 API 等价语义；
- 插件 so 内部崩溃（native 崩溃直接终止进程，无法在 Java 层拦截或上报）；
- 业务错误使用 synthetic ID 调用宿主 Resources；
- 插件 module 名称冲突或使用错误 ClassLoader 的 bootstrap。

## 14. 兼容性范围

### 14.1 构建工具

已验证代表矩阵：

- AGP 3.5.4 / Gradle 5.4.1 / JDK 8；
- AGP 4.1.3 / Gradle 6.5 / JDK 8；
- AGP 7.3.1、7.4.2 / Gradle 7.5 / JDK 11；
- AGP 8.0.1–8.13.1 / 对应 Gradle / JDK 17+。

AGP 9.x 尚未纳入承诺。

### 14.2 Android Runtime

- minApi 默认 21；
- D8 以配置的 `minApi` 生成 DEX；
- 新 API overload 保持 Android 原生 API level 要求；
- 当前已在 LG LM-V600 真机完成插件 UI、双 ClassLoader、Activity/Service/Receiver/Provider 全流程验证；
- 上线前仍需扩展到 minSdk、主流 API、32/64 位、不同 ART/OEM 和低内存恢复矩阵。

## 15. 测试与验收

主要入口：

```bash
./scripts/verify.sh
./scripts/verify-plugin-modes.sh
./scripts/verify-agp-compatibility.sh
bash ./scripts/verify-plugin-showcases.sh
```

JVM 单元测试统一为 JUnit 4（各模块 `test` 及 `lifecycleTest`、`runtimeCoreTest`、`activityApiPolicyTest`），
`verify.sh` 通过 `scripts/junit-summary.py` 汇总 JUnit XML，任一用例失败或没有用例运行即失败。当前 224 个用例（`x2c-plugin-runtime` 的单元测试在 debug/release 各跑一遍）：

| 套件 | 用例 | 覆盖 |
|---|---:|---|
| `ResourceCompilerSelfTest` | 72 | 解析、超大资源集与 2000 个 View 的布局拆分、AAPT2 文本规则、R2/host ID、多 layout、View/LayoutParams/custom view、values/drawable、bitmap lock、fail-closed |
| `ActivityJarTransformerSelfTest` | 18 | 组件基类转换、final API bridge、方法引用、Activity API 代理表、依赖闭包、direct registry |
| `DesugaringBoundaryVerifierSelfTest` | 11 | 宿主接口 default/static/lambda/super 调用的脱糖边界 |
| `ResourceNameVerifierTest` | 11 | 资源名检查：拼写错误、多宿主版本、可选探测、句柄来源、数据流与动态名称 |
| `NativeLibraryVerifierSelfTest` | 5 | 插件 so：ABI/ELF 架构、16 KB 对齐、`DT_NEEDED` 白名单、目录布局、native 方法必须有 so（合成 ELF，无需 NDK） |
| `PluginCrashGuardTest` | 6 | 连续崩溃熔断：按页面隔离、冷却重试、版本隔离、损坏记录 |
| `PluginRepositorySelfTest` | 16 | 下发：配置门禁、续传、篡改、超时、降级/签名/ABI、配额、清理、兜底（本地 HTTP 服务端）；so 按进程 ABI 解压、篡改恢复与拒绝 |
| `ActivityLifecycleRegistryTest` / `X2cImagesTest` | 12 / 7 | 生命周期回调身份与顺序（API 21/28/29/35）、图片请求生命周期（Android doubles） |
| `PluginSlotAllocatorTest` / `PluginServiceSlotsTest` / `ActivityApiPolicyTest` | 12 / 5 / 2 | slot 分配、池满降级与进程死亡恢复；代理表与 runtime、compileSdk 一致性 |
| `PluginHostConfigTest` / `PluginDescriptorSelfTest` | 3 / 1 | 主题表契约；descriptor canonical bytes 与签名 |
| `PublicApiSafetyTest` | 4 | 用空参数逐个调用全部公开入口（init 前后各一遍），任何非受检异常都算失败；新增公开方法自动纳入 |
| `PluginRoutesTest` | 6 | 路由解析与匹配 |
| `ModeParityTest` | 9 | 两种模式行为一致；没有 `x2c-plugin-runtime` 时路由仍可用 |
| `TransformedSourceTest` / `DexJarTaskTest` | 7 / 2 | 转换后的真实源码通过 JVM 校验；D8 打包与多 DEX |

构建与设备验证：

- class-only JAR、DEX-only JAR、consumer APK、normal AAR；configuration cache 与 Android Studio
  generated source model；AGP 3.5.x–8.x 代表矩阵（`verify-agp-compatibility.sh`，需要对应 Gradle 发行版）；
- **LayoutInflater 差分**：`fixtures/inflater-diff` 以普通模式编译插件 fixture 的全部 framework 布局，
  设备上分别用系统 `LayoutInflater` 与 X2C 生成代码在相同父容器中 inflate、measure、layout，逐节点比较
  类型、通用 View 属性、LayoutParams、TextView/ImageView/CompoundButton/ProgressBar/LinearLayout 等控件
  状态以及布局后的位置尺寸；`verify-plugin-showcases.sh` 第 4 步断言 `INFLATER DIFF PASS`；
- 真机四种 launchMode、Activity Result、Service、Receiver、Provider、跨插件导航、Activity API 代理
  回调与 `finish()` 路由。

## 16. 生产化路线图

### P0：发布安全与兼容

- ~~descriptor 增加 host/facade API 版本范围~~：改为由服务端按宿主版本约束下发区间，客户端只在超时兜底时
  绑定宿主 versionCode；
- 自动生成或审计插件对宿主 facade 的依赖和 R8 keep rules；
- ~~宿主侧插件包管理与可观测性~~：已由 `X2cPluginManager`/`PluginRepository`/`X2cMonitor` 实现，见
  [PLUGIN_DELIVERY](PLUGIN_DELIVERY.md)；灰度、kill switch 与回滚由服务端配置完成；
- 进程死亡/冷恢复：插件未加载时容器关闭并上报，宿主在服务端配置返回、插件加载后重新路由；
- 扩展真机/API/OEM/R8 矩阵。

- 插件存储跨进程文件锁（当前仅进程内锁，多进程应用只能在主进程应用配置）；

### P1：资源与 UI

- 评估 `<merge>`、vector/nine-patch（ripple、`style=`、`?android:attr` 已支持），并继续扩充 include 差分用例；
- 增加标准 inflater 差分测试；
- 生产级 Coil/Glide adapter、磁盘缓存、离线占位和证书策略；
- AndroidX/Fragment/AppCompat 以独立适配层进入，不污染原生基线。
- 载荷摘要校验移出主线程（在应用配置时完成并缓存校验结果），降低 `load()` 首次打开耗时；
- 构建期检测需要 core library 脱糖的 API（`java.time` 等，minApi < 26）；
- 宿主中转能力：为通知/Deep Link/`PendingIntent` 提供“等待配置与加载后再启动插件页”的标准 API；
- ~~可选的声明 `configChanges` 的容器 Profile~~：已实现（`@X2cPluginActivity(configChanges = ...)`）。

### P2：纵深防御与运维

- AES-GCM envelope encryption + Android Keystore；
- 多发布方公钥（当前/下一把）与轮换策略；
- 下载调度与网络类型策略（后台续传、仅 Wi-Fi 下发大插件）；
- so 按 ABI 独立下发（descriptor 绑定各 ABI 摘要，只下载当前进程 ABI），以及依赖 AAR 自带 so 的收集；
- 服务端 capability catalog 和自动兼容矩阵；
- ~~下载磁盘配额、清理和观测~~、~~插件安装/启动/组件/图片统一事件与错误码~~：见 PLUGIN_DELIVERY；
- 端到端 tracing（跨宿主业务链路的 trace id 串联）。

## 17. 关键设计决策摘要

| 决策 | 结论 | 原因 |
|---|---|---|
| 插件发布物 | DEX JAR，不是 AAR | DexClassLoader 可直接加载；不携带 resource table |
| normal 发布物 | 标准 AAR | 保留 Android 原生资源和 Manifest 语义 |
| XML 运行时 | 不保留、不解析 | 编译期生成 Java，降低运行时 I/O 和资源注入复杂度 |
| 未支持能力 | 构建失败 | 避免错误 UI 或不可预测运行时 fallback |
| X2C 初始化 | Application 一次 | 稳定 Context/host loader，避免每次资源访问重复 init |
| 业务 generated 依赖 | 禁止直接依赖 | 通过 `X2C.resources(anchor)` 隔离生成细节 |
| ClassLoader | runtime parent-first，business plugin-first/host fallback | 保持 runtime 唯一，同时允许插件私有实现和宿主业务共享 |
| Host API | 无加载白名单 | 遵循标准父 ClassLoader 可见性；facade 是 ABI 规范而非加载限制 |
| BaseActivity | 插件私有复制并转换 | 宿主原始 Activity 根不能作为逻辑插件 Activity 根 |
| 组件创建 | generated registry 直接 `new` | 热路径无业务反射，类型错误尽量前移到构建期 |
| 安装 | 签名 + hash + 防降级 + 原子只读文件 | 确保来源、完整性与文件事务 |
| 热更新 | 新进程激活 | 无法证明旧组件 token/bind/pending/provider 调用已全部释放 |

## 18. 相关文档

- [可行性与支持矩阵](FEASIBILITY.md)
- [Activity 插件设计](ACTIVITY_PLUGIN.md)
- [Android 插件组件协议](PLUGIN_COMPONENTS.md)
- [插件下发、加载与可观测性](PLUGIN_DELIVERY.md)
- [pluginMode 安全切换指南](PLUGIN_MODE.md)
- [Fixture 使用与验证](../fixtures/README.md)
- [项目入口](../README.md)
# XML2Java 关闭路径

`x2cEnable=false` 或未配置 X2C 时，普通 AAR 保留资源，生成任务只清理旧源码并写 `SYSTEM_RESOURCES` 报告。业务通过宿主 runtime 的 `SystemX2cResourceProvider` 按资源名称查询 Android ID；Activity 的字符串布局 API 交给原生 `LayoutInflater` / `Activity.setContentView`。此路径不需要生成 R2、X2cModule、X2cLayouts、ProviderImpl 或 bootstrap。

有生成模块时仍通过 anchor 对应 ClassLoader 查找 bootstrap；只有宿主 ClassLoader 内缺失 bootstrap 才允许系统 fallback，独立插件缺失 bootstrap 会加载失败；页面代码中的查找则上报 `API_MISUSE` 并返回不可用句柄。系统资源句柄持有请求 Context，应遵循该 Context 的生命周期，避免跨 Activity 静态缓存。
