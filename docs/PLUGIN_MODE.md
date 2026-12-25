# pluginMode 安全切换指南

`pluginMode` 只控制资源编译模型，不代表一个普通 AAR 可以在不调整依赖和 Manifest 的情况下直接变成动态插件。安全切换必须同时核对输出物、依赖方式、组件声明和宿主初始化。

## 30 秒安全选择

```text
需要服务端后发、DexClassLoader、无 res/resource table
  -> pluginMode=true -> x2cBuild<Variant> -> x2c<Variant>DexJar

需要标准依赖、Manifest merge、原生 Resources/本地图片
  -> pluginMode=false -> x2cBuild<Variant> -> assemble<Variant>/AAR
```

同一业务如果必须发行两种形态，优先使用两个 publishing module，共享源码而不共享 Manifest/依赖配置。
不要只改一个 boolean 后直接发布：这两种形态的运行时依赖、组件声明和图片策略也不同。

## 推荐：用一个严格的 Gradle Property 控制

插件默认读取 `x2c.pluginMode`。没有配置时默认为 `true`，非法值会在配置阶段直接失败，不会把拼写错误静默解释为 `false`。

```bash
# 动态、无资源的 DEX JAR
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=true

# 普通 AAR
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=false

# 等价 CLI；脚本会校验最终 JAR/AAR 和 report，而不只判断 Gradle exit code
./scripts/build-x2c-artifact.sh --module :library --mode plugin --variant release
./scripts/build-x2c-artifact.sh --module :library --mode normal --variant release
```

如果 `build.gradle(.kts)` 中显式调用了 `pluginMode.set(...)`，显式配置优先于命令行 convention。需要快速切换的 module 应删除硬编码，或统一写成：

```kotlin
val pluginBuild = providers.gradleProperty("x2c.pluginMode")
    .map { value ->
        when (value.lowercase()) {
            "true" -> true
            "false" -> false
            else -> error("x2c.pluginMode must be true or false: $value")
        }
    }
    .orElse(true)

x2c {
    pluginMode.set(pluginBuild)
    generatedPackage.set("com.example.feature.generated")
    minApi.set(21)
}
```

不要在同一次 Gradle invocation 中用不同值构建同一 module。`pluginMode` 是 module 级配置，不是 variant/flavor 级配置。

短期本地切换可以使用 `-Px2c.pluginMode=true|false`；团队/CI 应把它写成显式 job 参数。不要靠修改
`build/generated`、删除 task output 或在用户级 `~/.gradle/gradle.properties` 隐式切换。若 module 中使用了
`pluginMode.set(...)`，该显式值优先于 property convention，命令行不会覆盖它。

## `pluginMode=true` 检查表

- 应用 `dev.x2c.codegen`；需要动态 Android 组件时同时应用 `dev.x2c.activity-plugin`。
- 业务 module 使用 `compileOnly` 编译 `x2c-runtime`、`x2c-plugin-api`、`x2c-plugin-runtime`、
  `x2c-plugin-base`；最终宿主唯一持有这些公共 class。
- compileOnly 业务 Base 只以 `@X2cPluginBase` 提取最小转换单元；analytics/账户/网络等未进入 payload 的
  业务类由 PluginClassLoader 自动回退宿主，无需声明专用注解。必须随插件隔离的实现才放入 `include`。
- `AndroidManifest.xml` 不声明插件 Activity、Service、Receiver 或 Provider。系统只认识 runtime AAR 预声明的非导出代理容器。
- 每个同时加载的 JAR 必须使用唯一 `x2c.pluginId` 和唯一 `x2c.generatedPackage`。
- 位图必须经过不可变 asset lock/CDN 流程；最终 `codegen.jar` 只能包含 class，DEX JAR 只能包含 `classes.dex`（超过 64K 方法时另有 `classes2.dex` 等）和 `lib/<abi>/*.so`。
- 仅 plugin 模式会启用 plugin-first Provider：string/color/bool/integer/dimen/fraction/array/drawable
  已由插件声明时使用插件 generated class/CDN，插件未声明时才回退宿主 `Resources`。`id/layout` 永远
  保持 synthetic ID，不回退宿主。插件 bitmap 始终走 CDN；宿主独有 drawable 通过
  `X2cResources.getDrawable()` 同步获取。动态查询的宿主资源需由静态引用或 `tools:keep` 防止 shrink。
- `R2.id` 使用 `0x70xxxxxx` 专用 View ID 空间，支持 `setId/findViewById`、keyed `setTag` 和布局
  ID 关系；它不是 `resources.arsc` 条目，禁止传给宿主 `Resources` API。
- 宿主兜底仅用于业务代码通过 `X2cResources` 显式查询的宿主独有名称；插件 XML/generated drawable 的引用
  仍必须由插件声明，未知名称保持构建期失败。
- 宿主只在真实 `Application` 初始化一次
  `X2C.init(application, PluginHostConfig)`。插件 Activity 通过 `themeKey` 选择宿主预注册的
  真实 `R.style`，通过 `windowProfile` 声明 `OPAQUE` 或 `TRANSLUCENT` 容器；字符串 style name 只在
  初始化时经 `getIdentifier` 解析一次。宿主已有 Style 可直接注册，安装阶段会校验 Profile。完成初始化、验签并创建
  ClassLoader 后调用：

```java
// throws PluginException（受检异常）：能否安装取决于下发的插件
PluginComponentRegistry registry =
        PluginComponentManager.loadAndInstall(appContext, pluginClassLoader);
```

- 不再调用 `R2.init()`，也不要从业务源码直接依赖 generated implementation。

推荐验证：

```bash
./gradlew :library:x2cReleaseJar :library:x2cReleaseDexJar
jar tf library/build/outputs/x2c/release/codegen.jar
unzip -l library/build/outputs/x2c/release/codegen-dex.jar
```

报告 `build/reports/x2c/release/report.json` 必须包含 `"mode": "PLUGIN_SYNTHETIC_IDS"`；转换报告必须列出 generated `ComponentRegistry` 和所有组件。

## `pluginMode=false` 检查表

- 输出物是 AAR，不是动态 DEX JAR；使用 `assembleRelease`/`bundleReleaseAar`。
- 原始 `res/`、位图和正常 Android Manifest 必须保留并合并到宿主。
- library 使用 `api` 或 `implementation` 依赖 `x2c-runtime`，由 application ClassLoader 正常加载。
- Activity、Service、Receiver、Provider 由 Android framework 按 Manifest 原生创建，不执行插件组件 superclass transform。
- Activity 主题只遵循合并后的原生 Manifest：Activity 自身的 `android:theme` 优先，未声明时才继承
  application theme。源码中即使保留 `@X2cPluginActivity(themeKey=...)`，normal 模式也不会读取或应用
  `themeKey`，也不需要 `PluginHostConfig`。
- `R2` 是无状态查询 facade，通过模块 Provider/宿主 `Resources` 解析最终资源 ID；没有 `R2.init()`。
- 不安装 plugin-first wrapper，也不执行插件/宿主资源分派逻辑；资源行为完全由标准 AAR 合并后的
  Android `Resources` 决定。即使 `x2cEnable=true`，也只有布局被编译成代码：字符串、颜色、尺寸、drawable 等在运行时用
  inflate 的 Context 读取，因此宿主同名覆盖、`values-*`/`drawable-*` 限定符、深色模式、vector 和 9-patch 都按原生生效；
  build type/flavor 的同名布局按 source set 优先级取后者。限定符布局（如 `layout-land`）无法编译成代码，构建会提示
  为该模块设置 `x2cEnable=false`。
- 单个布局不受 Java 方法 64 KB 上限的限制：很大的布局会自动拆成多个私有方法，两种模式相同。
- 宿主开启 R8 时无需额外规则，`x2c-runtime` 自带生成模块的 keep 规则。
- 不需要 asset lock，也不应运行 `x2c<Variant>Jar`/`x2c<Variant>DexJar`；两者都会明确失败，因为 normal class 不能脱离宿主 resource table。若误运行组件转换 task，也会报错 `Android component transformation requires x2c.pluginMode=true`。
- 双模式 module 可以保留 `dev.x2c.activity-plugin`，normal 路径不会依赖或执行转换 task；此时 framework
  仍根据合并后的 Manifest 创建组件。直接误执行转换/JAR/DEX JAR task 会在执行期明确失败。

推荐验证：

```bash
./gradlew :library:x2cBuildRelease -Px2c.pluginMode=false
unzip -l library/build/outputs/aar/library-release.aar
```

报告必须包含 `"mode": "HOST_RESOURCE_IDS"`，AAR 中应存在预期的 `res/layout`、`res/values`、drawable 和 Manifest 组件。

## 两种模式共用的业务 API

下列写法在两种模式下行为一致，业务源码不需要按模式分目录：

| 需求 | 统一写法 |
|---|---|
| 设置/加载布局、读取资源 | `X2C.setContentView(...)`、`X2C.resources(context, Xxx.class)` |
| 复数 | `res.getQuantityString(name, count, args...)` |
| 加载图片 | `res.loadImage(view, name[, listener])`，名称不存在时回调 `onFailure` |
| 打开页面 | `X2cRouter.open(context, "x2c://<pluginId>/<route>")`；AAR 模式由宿主 `registerBundledRoute` |
| 需要系统真实 Activity | `X2C.frameworkActivity(activity)` |
| 生命周期监听 | `X2C.registerActivityLifecycleCallbacks(Xxx.class, callbacks)` |

这些 API（包括 `X2cRouter` 和组件注解）都在 `x2c-runtime` 中，AAR 只需要依赖它。只有要加载下发插件的宿主才依赖
`x2c-plugin-runtime`，它带有 128 个容器 Activity 声明；没有它时，未登记的插件路由回调 `NOT_CONFIGURED`。

## 单 module 双模式时还必须切换的内容

仅适合确实需要从同一源码发布两种 artifact 的工程：

| 项目 | `true` | `false` |
|---|---|---|
| 发布物 | class-only JAR / DEX JAR | AAR |
| runtime/base 依赖 | `compileOnly`，宿主持有 | `api`/`implementation` |
| 业务组件 Manifest | 不声明 | 正常声明 |
| 组件 annotation/transform | 使用 | 不执行 transform |
| Activity 主题来源 | `themeKey` -> 宿主不可变主题表；`windowProfile` -> 固定容器 | 合并后的 Manifest `android:theme` |
| 位图 | asset lock + CDN | 保留在 AAR |
| 加载 | 验签、独立 ClassLoader、`PluginComponentManager` | application ClassLoader |

建议为两种模式使用独立 publishing module；共享业务源码可以放到普通 Java/source module。这样可避免条件 Manifest、条件依赖和错误发布物混用。仓库中的 `fixtures/producer` 与 `fixtures/normal-library` 就是两条独立、可同时验证的基线。

如果确实使用单 module，必须像 `fixtures/producer` 一样让同一个 Provider 同时控制 `x2c.pluginMode`、
`compileOnly`/`api` 依赖和 plugin/normal Manifest。只让生成器读取 boolean、却把依赖或 Manifest 写死，虽然
可能编译成功，但产物语义并不安全。

自定义 View 的 `IMAGE_ASSET` setter 在 plugin 模式接收 `ImageAsset`，normal 模式接收宿主
`Drawable`。同一 View 若要双模式复用，应为相同 setter 名提供这两个 overload；这样 bitmap 在插件模式走
CDN metadata，在普通模式仍来自 AAR resource table。

## 切换后的安全回归

```bash
./scripts/verify-plugin-modes.sh
./scripts/verify.sh
```

Gradle task 已把 `pluginMode` 声明为输入，正常切换不依赖手工删除 generated 目录。如果怀疑旧 IDE 模型或第三方缓存污染，只在诊断时执行一次 `./gradlew clean` 后重新 Sync；不要手工修改 `build/generated` 文件。

动态插件升级必须在新的应用进程中安装。当前 runtime 会拒绝重复 `pluginId` 和热卸载：系统仍可能持有
Activity token、Service bind/start transition、广播 pending result 或 Provider 调用，局部删除 registry
无法证明安全。生产更新流程应下载并验签新版本、记录待激活版本，然后在下次受控进程启动时安装。
# XML2Java 可选开关

普通 AAR 可配置 `x2c { pluginMode.set(false); x2cEnable.set(false) }`，保留原生资源并通过 runtime 的系统 Provider 按名称加载，不生成 Java。未配置任何 X2C 参数时行为相同；已配置模块时 `x2cEnable` 默认开启。空配置块不算启用配置，若需要仅启用默认设置，请写 `x2cEnable.set(true)`。

构建命令：`./scripts/build-x2c-artifact.sh --mode normal --x2c-enable false`。Gradle 参数为 `-Px2c.pluginMode=false -Px2c.enable=false`。开关独立于构建模式，资源为空的插件 JAR 要求生成开启，非法组合会报错。切换无需 clean，生成任务会清理旧源码，回归脚本也检查 AAR 中没有残留生成 class。

业务代码可统一使用 `X2C.setContentView(this, "content")` 与 `X2C.resources(this, MyActivity.class)`。普通系统路径以 Activity Context 保留主题，inflate 采用 Android 原生返回值和 `<merge>` 语义。本地图片使用 `resources.loadImage` 时直接读取 drawable，无需 CDN loader；其 ImageAsset 使用 `android.resource://`，hash/mime 为空、bytes 为 0。
