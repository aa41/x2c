# Plugin-mode integration

Use this mode only for Android-loadable code delivered outside the host APK. The delivery artifact
is a DEX JAR without Android resources, assets, or Manifest components. It may package the plugin
module's own native libraries as `lib/<abi>/lib*.so` (see "Native libraries" below).

## Producer module

1. Apply `com.android.library`, `dev.x2c.codegen`, and—when any Android component is included—
   `dev.x2c.activity-plugin`.
2. Configure `pluginMode=true`, `x2cEnable=true`, a globally unique stable `pluginId`, a unique
   `generatedPackage`, and `minApi`. Configure `assetLockFile` only when bitmaps exist and
   `customViewsFile` only when custom View contracts exist.
3. Use `compileOnly` for `x2c-runtime`, `x2c-plugin-runtime`, `x2c-plugin-base`, and the annotation
   API visible to source. The payload must not contain those host-owned classes.
4. Keep the plugin Manifest free of business Activity, Service, Receiver, and Provider declarations.
   The host runtime AAR contributes fixed non-exported containers. Plugin Activity themes never
   come from a plugin Manifest; `@X2cPluginActivity.themeKey` selects a host-registered style and
   `windowProfile` selects the compatible Opaque or Translucent container family.
5. Mark only concrete plugin component entries:

   ```java
   @X2cPluginActivity(
           launchMode = PluginLaunchMode.SINGLE_TOP,
           themeKey = "commerce.dialog.v1",
           windowProfile = PluginWindowProfile.TRANSLUCENT)
   public final class DetailActivity extends Activity { }

   @X2cPluginService
   public final class SyncService extends Service { }

   @X2cPluginReceiver
   public final class RefreshReceiver extends BroadcastReceiver { }

   @X2cPluginProvider(authority = "com.example.feature.data")
   public final class FeatureProvider extends ContentProvider { }
   ```

   Entries must be public, concrete, and have a public no-argument constructor. Intermediate base
   classes in the same payload are transformed through the inheritance closure without an entry
   annotation.
6. A normal shared business base can live in a larger project:

   ```java
   @X2cPluginBase(include = {PluginPrivateHelper.class})
   public abstract class BusinessBaseActivity extends Activity { }
   ```

   The host uses `implementation(project(":business-base"))`; the producer uses `compileOnly`.
   Only the selected base chain, nest/inner classes, and explicit `include` closure are copied into
   the payload. Other compile-only references resolve from the host ClassLoader and therefore need
   stable public ABI plus host shrinker keep rules.
7. Replace Android resource access in plugin business code with `X2cResources`. Do not import
   Android `R`, generated `R2`, `X2cLayouts`, or `X2cModule`. The compiler rejects resource-table,
   styleable, and dynamic resource APIs in plugin bytecode.

## Activity API rules

A plugin Activity is a delegate that the framework never attaches; the host container is the real
Activity. Every `android.app.Activity` API is classified by the compiler's proxy table
(`activity-compiler/src/main/resources/dev/x2c/plugin/compiler/plugin-activity-api.txt`):

- callback: the container forwards the framework call. Override normally and call `super`.
  Lifecycle, `onActivityResult`, `onRequestPermissionsResult`, `onConfigurationChanged`,
  `onBackPressed`, `finish()`, `dispatchTouchEvent`/`onTouchEvent`, `dispatchKeyEvent`/`onKeyDown`/
  `onKeyUp`/`onKeyLongPress`, `onAttachedToWindow`/`onDetachedFromWindow`, multi-window/PiP/top-resumed
  changes, options and context menu callbacks.
- delegate: `PluginActivity` implements it on the container (Window, content, findViewById,
  Intent, start/finish variants, task, orientation, title, theme). Overridable; the framework does not
  call it on the delegate.
- redirect: the call site runs on the container. Do not override. Includes
  `getOnBackInvokedDispatcher`, `shouldShowRequestPermissionRationale`, `hasWindowFocus`,
  `isInMultiWindowMode`, `getCallingPackage`, `getReferrer`, `startIntentSender(ForResult)`,
  `createPendingResult`, `setShowWhenLocked`, `setTaskDescription`, `reportFullyDrawn`, ActionBar,
  menu open/invalidate, `overrideActivityTransition`, shared-element transitions, PiP, action mode.
- deny / unlisted: build failure. Notable denials: Activity-level lifecycle callback registration
  (use `X2C.registerActivityLifecycleCallbacks`), `getCallingActivity`, manifest-parent up navigation,
  `startActivityIfNeeded`, framework Fragment/Loader managers, non-configuration instances.

Calls through a plugin-typed receiver or `super` fail the build when unsupported. Calls through an
`android.app.Activity`-typed parameter in helpers get a runtime guard: for a plugin
delegate the call is reported as `UNSUPPORTED_ACTIVITY_API` and runs on the host container. When running an API on the host container is
genuinely correct, call `X2C.frameworkActivity(activity).api(...)`. Plugin code must not call
third-party SDKs directly; list the needed capabilities as host-provided interfaces instead.

Back handling: apps targeting Android 16 do not receive `onBackPressed()` or `KEYCODE_BACK` on
Android 16+ devices (native Activities included). Screens with internal back state must register an
`OnBackInvokedCallback` via `getOnBackInvokedDispatcher()` (API 33+) only while that state is active,
and keep `onBackPressed()` for older devices. Exit animations belong in a `finish()` override, which
also runs for system back.

## Resources and images

- Plugin-declared supported values/drawables are plugin-first. A supported value/drawable name not
  declared by the plugin may fall back to the host through explicit `X2cResources` lookup.
- `id` and `layout` remain plugin synthetic identities and never fall back to host IDs.
- Plugin layout XML automatically infers unresolved string/color/bool/integer/dimen/drawable names
  as host dependencies. Generated drawable references must still resolve inside the plugin model.
  Module initialization fails before registration when the installed host lacks an inferred name.
- Plugin bitmaps become HTTPS metadata. Upload outside Gradle, content-address by SHA-256, and commit
  the immutable `x2c-assets.lock.json`. The host installs one verified image loader. A host-only
  local drawable may be requested by name, but a plugin bitmap of the same name wins.
- Dynamically named host fallback resources need a static host reference or Android `tools:keep`
  when resource shrinking is enabled.

## Host application

1. Ensure the resolved application graph contains exactly one copy of all five host modules:
   runtime, plugin API, plugin base, loader, and plugin runtime. Direct `implementation`
   declarations are easiest to audit; plugin API may also arrive transitively through plugin
   base/runtime. The host may implement shared business APIs used through ClassLoader fallback.
2. Initialize the plugin runtime once in the real `Application`, after hardening/proxy ClassLoader
   setup is stable. The host owns an immutable theme-key table; plugin code never embeds host style
   IDs:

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

   Prefer direct `R.style` IDs. The string overload resolves a local host style once with
   `getIdentifier`; keep name-only styles with a static reference or `tools:keep` when shrinking.
   Existing host-native Styles can be registered directly. The runtime classifies each Style as
   Opaque or Translucent and rejects a mismatch with the Activity's `windowProfile` before launch.
   Floating, NoDisplay, ActionBar, and qualifier variants that change profile fail closed. New
   host styles may inherit `X2cPluginContainer.Opaque` or `X2cPluginContainer.Translucent`.
   Install the image loader before plugin UI requests images.
3. Deliver plugins with `X2cPluginManager` (docs/PLUGIN_DELIVERY.md). X2C never calls the
   configuration API: the host fetches and parses its own server response into `PluginSpec`s
   (signed descriptor + signature bytes, payload URL, optional size and fixed entry class). Nothing
   loads before `applyConfig` returns a result; only after the host's request explicitly timed out may
   it call `applyTimeoutFallback()`, which reuses versions the server confirmed for the same host
   versionCode. Production private keys belong in an external publisher/CI signer; the APK pins
   public keys only.
4. `load(pluginId)` on the main thread re-verifies the payload, creates one independent
   `PluginClassLoader`, installs the generated component registry and registers the entry resource
   module. Do not hand-roll these steps when the manager is available.
5. Open pages with `X2cRouter`: plugin Activities declare `@X2cPluginActivity(route = "/detail",
   entry = true|false)` (routes unique per plugin, at most one entry); callers use
   `X2cRouter.open(context, "x2c://<pluginId>/<route>?k=v", options)`, which checks configuration,
   optionally waits (`waitForReadyMs`), loads, resolves the route and reports failures through the
   callback and `x2c.router.open`. Hosts register `x2c://host/<route>` pages with
   `registerHostRoute` so plugins never name host classes; interceptors handle login/degradation.
   Same-plugin explicit Intents keep working; `PluginActivityManager` remains for class-name launches.
6. Forward `X2cMonitor` events to the host crash/analytics pipeline and aggregate failures by
   `pluginId + versionCode + errorCode`; the server uses that to roll back or disable.

```java
// Application.onCreate, after X2C.init(...)
X2cPluginManager.initialize(this, PluginRepository.Config
        .builder(pinnedPublisherPublicKey, X2cPluginManager.hostVersionCode(this))
        .build()); // .downloader(customTransport) to reuse the app's HTTP stack

// When the host's configuration response arrives (host-parsed)
List<PluginSpec> specs = new ArrayList<>();
for (ServerPlugin item : response.plugins) {
    specs.add(PluginSpec.builder(item.descriptor, item.signature, item.payloadUrl)
            .expect(item.pluginId, item.versionCode)
            .payloadSize(item.size)
            .entryClassName(item.entryClass)
            .build());
}
X2cPluginManager.get().applyConfig(specs, result -> refreshPluginEntrances());

// Any thread: opens the plugin's entry page (or "/route"), loading it when needed
X2cRouter.open(context, "x2c://com.example.feature", X2cRouter.Options.builder()
        .waitForReadyMs(3000).callback(routeCallback).build());
```

Initialize the manager and apply configuration in the main process only (the store has no
cross-process lock). Plugins are not cold-start entry points by design: notifications, widgets,
deep links and `PendingIntent`s target host pages that route into plugins after loading.

Keep plugin entrances disabled until the configuration result makes them loadable. A
framework-restored plugin container whose plugin is not loaded yet finishes itself; route the user
from host UI once loading completes. The fixed entry class name and expected component set belong to
the signed server catalog/host compatibility contract; loading an arbitrary class name from
untrusted metadata is not a safe discovery mechanism. `SignedPluginInstaller` remains available as
a low-level API for hosts that manage delivery entirely themselves; it shares the same store.

## Capacity and lifecycle boundaries

- Activity containers: 8 slots for each `windowProfile + launchMode` pair, process-wide, doubled by a
  separate config-handling family for Activities that declare `configChanges` (128 fixed
  declarations total). A full pool never fails a launch: idle slots are reclaimed,
  `standard`/`singleTop` share live slots, and `singleTask`/`singleInstance` beyond 8 live instances
  open as `standard` with `CONTAINER_POOL_EXHAUSTED`. One plugin may declare at most 8
  `singleTask`/`singleInstance` Activities per family (build error).
- Service containers: 8 in use at once, process-wide. When all are busy, `startService` returns null
  and `bindService` returns false.
- Receivers are explicit/non-exported routes. Ordered state and `goAsync()` are bridged.
- Providers use virtual authorities and a supported ContentResolver subset. Unsupported caller
  identity and ProviderClient APIs fail the build.
- Hot unload/replacement is not supported. Download and verify the server-selected version, mark it
  pending, and activate it in a new application process. Rollback is a server action that re-signs
  known-good bytes under a higher `versionCode`.
- AndroidX/AppCompat/FragmentActivity/Material inheritance is currently outside the phase-one
  component transform and must fail closed.

## Required build result

- `report.json` mode is `PLUGIN_SYNTHETIC_IDS`.
- `report.json` records exact `inferredHostResources` and the
  `host-resource-dependencies=inferred-and-preflighted` invariant. Generated module initialization
  verifies every inferred host name/type before publishing its layouts.
- `activities.json` contains the expected registry, ABI, dependencies, and every annotated
  component, including each Activity `themeKey` and `windowProfile`.
- `codegen.jar` and `activity-plugin.jar` contain classes only.
- `codegen-dex.jar` contains a valid `classes.dex` (plus `classesN.dex` above 64K methods), optional `lib/<abi>/lib*.so` entries, and no
  runtime or resource payload. With native code, `native-libs.json` covers the host process ABI.
- A cold host process verifies, installs, loads, registers, and launches the plugin. Upgrade and
  rejection tests run in controlled fresh processes.

## Native libraries

A plugin may ship its own JNI libraries; they travel inside the signed DEX JAR and are extracted by
the host for the ABI of its process.

- Sources: the module's `src/<sourceSet>/jniLibs/<abi>/lib*.so` and directories added to
  `x2c.nativeLibraryDirectories` (same `<abi>/lib*.so` layout). Native libraries carried by
  dependency AARs are rejected; copy plugin-owned libraries into the module instead.
- The build fails when a library does not match its ABI directory, a 64-bit library is not aligned
  for 16 KB pages (`x2c.requireNative16KbAlignment` defaults to true), a `DT_NEEDED` entry is neither
  packaged for the same ABI nor a public NDK system library, or classes declare `native` methods
  while no library is packaged.
- Call `System.loadLibrary` from a plugin class, on first use. Host-side loaders (ReLinker, SoLoader)
  cannot see plugin libraries, and a plugin library cannot link against a host library.
- Package every ABI a target host process may run as. A host APK with only 32-bit libraries runs as
  a 32-bit process on 64-bit devices; a payload without that ABI fails with
  `NATIVE_ABI_UNSUPPORTED` at install time.
- A native crash kills the host process and produces no `X2cMonitor` event. Attribute it in the
  host's native crash reporter by library path (`files/x2c-plugins/<pluginId>/...`).
- Libraries are never unloaded or replaced in-process; a new version applies on the next cold start.
