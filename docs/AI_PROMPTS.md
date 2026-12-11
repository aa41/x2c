# AI 接入提示词

配合 `x2c-android-integration` Skill 使用的可复制提示词。人工接入请看 [接入指南](INTEGRATION_GUIDE.md)。

## 准备

在业务仓库安装 Skill（只装团队实际使用的工具）：

```bash
python3 <x2c 仓库>/scripts/install-x2c-skill.py \
  --tool claude --tool codex --scope project --target /path/to/android-project
# 升级 X2C 后校验 Skill 是否与仓库版本一致
python3 <x2c 仓库>/scripts/install-x2c-skill.py \
  --tool claude --tool codex --scope project --target /path/to/android-project --check
```

使用方式：

- Codex：提示词以 `$x2c-android-integration` 开头；
- Claude Code / Cursor / Gemini CLI / Copilot / OpenCode：以“使用 x2c-android-integration skill”开头，
  或直接粘贴下面的模板（Skill 会按描述自动匹配）；
- 不支持 Skill 的工具：把本仓库 `docs/INTEGRATION_GUIDE.md` 和 Skill 的 `references/` 一起提供给它。

所有模板共用的约定（已写进模板，不需要重复）：

- 先只读预检，给出方案和边界，确认后再改；
- 不提交、不推送、不安装 APK、不上传、不改服务端，除非明确要求；
- 结果按 Skill 的证据等级汇报：已配置 / 已构建 / 结构已验证 / 设备已验证 / 未验证。

`<尖括号>` 内为需要替换的内容。

---

## 1. 评估：这个模块能不能插件化（只读）

```text
使用 x2c-android-integration skill，只读评估 <模块，如 :feature-checkout> 能否以插件模式接入，
宿主模块是 <:app>。

要求：
1. 运行 Skill 的 preflight（--mode plugin --host-module <:app>），列出阻塞项和证据。
2. 扫描该模块：AndroidX/AppCompat/Fragment/Material 依赖、Manifest 组件、R/TypedArray/getIdentifier
   用法、不支持的资源（theme/style/styleable/vector/ripple/9-patch/qualifier）、assets、依赖 AAR 自带的 so
   与插件自有 so 的 ABI/16 KB 对齐/依赖（见接入指南 2.7）、
   Activity API 代理表之外的调用和重写（含 onBackPressed 在 Android 16 的适配）。
3. 输出：可直接接入 / 需改造（逐项列出改造点和工作量）/ 不建议（原因），以及建议留在宿主的部分。
不要修改任何文件。
```

## 2. 新建插件模块

```text
使用 x2c-android-integration skill，在 <项目根目录> 新建插件模块 <:feature-xxx>：
- pluginId = <com.example.xxx>，generatedPackage = <com.example.xxx.generated>
- 页面：<页面列表，如 XxxHomeActivity（standard，route=/home，entry）、XxxDetailActivity（singleTop，半透明，route=/detail）>
- themeKey：<如 xxx.home.light.v1>；共享 BaseActivity：<:business-base 的类名 / 无>
- 位图：<有/无>；自定义 View：<有/无>

要求：
1. 先运行 preflight，给出模块结构、依赖归属（X2C 运行时一律 compileOnly）和组件注解方案，等我确认。
2. 资源全部通过 X2cResources；不使用 R；插件 Manifest 为空。
3. 页面内返回逻辑同时实现 onBackPressed 和 OnBackInvokedCallback（Android 16）；插件代码不得直接
   调用三方 SDK，需要的能力列为宿主封装接口清单交给宿主实现。
4. 用 x2cBuildRelease（-Px2c.pluginMode=true -Px2c.enable=true）构建，运行 postcheck，汇报
   activities.json 中的组件、themeKey、windowProfile、runtimeAbiVersion 和 inferredHostResources。
5. 列出宿主需要配合的事项：主题表条目、需要 keep 的宿主类/资源。
```

## 3. 存量页面迁移为插件

```text
使用 x2c-android-integration skill，把 <模块> 中的 <页面类名列表> 迁移为插件页面，pluginId = <...>。

要求：
1. 只读分析每个页面：父类链（是否需要 @X2cPluginBase）、使用的 Activity API 是否在代理表内、
   资源与布局是否在支持范围、依赖的宿主类、与宿主其他页面的跳转关系。给出迁移方案后等我确认。
2. 页面中直接调用的三方 SDK（统计、支付、登录、分享等）列出来，改为调用宿主封装接口，并给出接口
   定义草案；通知/Deep Link 等冷启动入口保持指向宿主页面。
3. 迁移时保持业务行为不变：R 访问改为 X2cResources，跳转改为同插件显式 Intent 或
   PluginActivityManager（跨插件/回宿主），返回与 finish 动画按 Android 16 规则处理。
4. 遇到构建失败（代理表、资源、依赖闭包）按报错给出的替代方案修改，不要用反射绕过。
5. 构建并运行 postcheck；列出迁移前后行为差异、宿主需要 keep 的类和资源、未验证项。
```

## 4. 宿主接入

```text
使用 x2c-android-integration skill，为宿主 <:app> 接入 X2C 插件运行时。
- 插件清单：<pluginId、themeKey、windowProfile，或 activities.json 路径>
- 配置接口：<接口地址/现有配置 SDK 类名>，返回的插件条目字段：<如 config-entry.json 格式>
- 图片库：<Glide/Coil/自研>；网络库：<OkHttp/默认>；监控上报：<宿主上报类名>
- 发布方公钥：<base64 X.509 公钥 / 待提供>

要求：
1. 运行 preflight（--mode plugin --host-module <:app>），确认五个宿主模块各只有一份、X2C.init 位置
   （加固/壳 SDK 就绪之后）。
2. Application 中依次：X2C.init + PluginHostConfig（覆盖全部 themeKey，窗口结构与 windowProfile
   一致）、X2cImages.setLoader（桥接 <图片库>）、X2cMonitor 监听转发到 <上报类>、
   X2cPluginManager.initialize（需要时实现基于 <网络库> 的 PluginDownloader）。
3. 在配置接口回调中把插件条目转成 PluginSpec 并调用 applyConfig；仅在请求明确超时时调用
   applyTimeoutFallback。配置返回前插件入口保持不可用。
4. 插件入口统一用 X2cRouter.open("x2c://<pluginId>/<route>")，onFailed 走 <兜底方案>；插件需要打开的
   宿主页面用 X2cRouter.registerHostRoute 注册；需要时添加登录等拦截器。
5. 补充 R8 keep（插件调用的宿主 API 与三方库）和资源保留（inferredHostResources、按名称访问的 style）。
6. 构建 release（开启混淆）并汇报；设备验证只在我确认后进行：冷启动、覆盖安装升级、
   杀进程后从最近任务恢复。
```

## 5. 接入发布流水线

```text
使用 x2c-android-integration skill，为插件 <:feature-xxx> 设计发布流水线，CI 平台是 <...>，
私钥存放在 <密钥库/HSM>，CDN 是 <...>，配置服务是 <...>。

要求：
1. 构建：x2cBuildRelease（插件模式），归档 codegen-dex.jar、activities.json、report.json。
2. 签名：生成 7 行描述文件（runtimeAbiVersion 与 dependencyClosureSha256 取自 activities.json）并用
   SHA256withRSA 签名；若流水线能访问 X2C 仓库，使用 scripts/sign-plugin-payload.sh。私钥不得落盘到
   代码仓库或日志。
3. 上传：CDN 地址包含 SHA-256 且不可覆盖；生成配置条目（descriptor/signature 为 base64）。
4. 版本：versionCode 严格递增；回滚 = 用更高 versionCode 重新签名已知可用包；按宿主 versionCode
   下发允许区间；先灰度。
5. 输出流水线脚本/配置、回滚操作手册和需要的监控告警（按 pluginId + versionCode + errorCode 聚合）。
不要实际上传或修改线上配置。
```

## 6. 报错排查

```text
使用 x2c-android-integration skill 排查以下问题：
- 现象：<构建失败 / 运行崩溃 / 插件不可用 / 页面行为异常>
- 报错或 X2cMonitor 事件：<粘贴完整报错、errorCode、事件属性>
- 环境：<模块、构建变体、AGP 版本、设备型号与 Android 版本、宿主与插件 versionCode>

要求：
1. 先对照 Skill 的 troubleshooting 定位原因，说明依据（代码位置、报告字段、日志）。
2. 给出最小修复；不得用反射、降低校验、复用 versionCode 或关闭防降级来绕过。
3. 说明需要的验证步骤，以及修复是否需要插件重新构建/重新签名/宿主发版。
```

## 7. 升级 X2C 版本

```text
使用 x2c-android-integration skill，把项目中的 X2C 从 <旧版本> 升级到 <新版本>。

要求：
1. 对比新旧版本的组件 runtime ABI（PluginActivityRegistry.CURRENT_RUNTIME_ABI）。ABI 变化时，
   列出所有需要重新构建并以更高 versionCode 重新签名的插件，并说明新宿主上线后旧插件会被拒绝，
   需要服务端按宿主版本区间下发新插件。
2. 检查新版本代理表、资源支持范围的变化对现有插件代码的影响（重新构建即可发现）。
3. 用 install-x2c-skill.py --check 确认已安装的 Skill 与新版本一致，必要时 --replace 更新。
4. 构建宿主与全部插件，运行 postcheck，汇报结果与未验证项。
```
