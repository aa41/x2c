# Troubleshooting

Use evidence from `report.json`, `activities.json`, archive listings, generated-source task inputs,
merged Manifest, ClassLoader identities, and a focused logcat. Do not work around failures by
copying runtime classes or resources into the plugin payload.

## Build and IDE

### Generated source exists but JavaCompile cannot see it

Confirm the matching `x2cGenerate<Variant>` task ran, the canonical directory is
`build/generated/java/x2cGenerate<Variant>/`, and JavaCompile depends on/includes it. Re-sync the IDE
after a successful model build. Do not import generated classes from business source as a fix.

### `x2cGenerate` did not run

Check whether the module has a meaningful `x2c {}` configuration and `x2cEnable=true`. An absent or
empty block intentionally selects system resources in normal integration. Plugin mode requires
generation and must fail if disabled.

### Configuration-cache reports `Task.project` at execution time

Move project-derived paths/providers into annotated task properties during configuration. Task
actions must use those properties or injected filesystem services, not `getProject()`.

### Style cannot be inlined / custom theme attribute

Plugin styles are build-time macros: items must be `android:` attributes and parents must be plugin
styles. Rewrite `parent="@android:style/..."`/AppCompat/host parents into the plugin's own style, and
replace `?attr/custom` with `?android:attr/...` or an explicit value.

### Unsupported XML/styleable/qualifier/vector error

This is a product boundary, not a parser fallback request. Redesign into the supported generated
subset, move that screen/resource to normal AAR mode, or implement and test the missing compiler
feature. Never silently retain XML in a resource-free plugin.

### Component transform cannot close an Activity base chain

The entry needs `@X2cPluginActivity`. Same-payload base classes need no annotation. A base from a
compile-only business project must have `@X2cPluginBase`; the host must also contain that project.
Unmarked host-only `BaseActivity extends Activity` and current AndroidX/AppCompat bases cannot be
used as the plugin delegate root.

## Runtime and resources

### `IllegalArgumentException: The key must be an application-specific resource id`

Old plugin payloads generated `0x00xxxxxx` View IDs and cannot be used as keyed tags. Rebuild with a
version that emits `0x70xxxxxx`, increment the signed payload version, and activate it in a fresh
process. Do not substitute a host `R.id` because that breaks plugin isolation.

### `AbstractMethodError` on `ImageLoadListener`

Host and independently desugared plugin DEX may disagree about interface default methods. Rebuild
against the current listener ABI, implement every callback, or extend host-owned `ImageLoadAdapter`.
Increment payload version and test from a cold process.

### Resource returns host value when plugin declares the same name

Confirm business code obtained `X2cResources` from a plugin anchor class, the bootstrap came from
the same PluginClassLoader, and the generated provider declares that name. `X2C.resources(context)`
without an anchor is not evidence of plugin ownership.

### Host-only resource is not found

Only supported value/drawable types use plugin-to-host fallback, and lookup uses the host package.
Check the exact name/type, host APK resource table, shrinker removal, and `tools:keep`. A layout XML
reference is inferred automatically in plugin mode. Inspect `report.json.inferredHostResources` to
audit the exact host contract. Normal mode does not infer missing layout resources.

### `ClassNotFoundException`, `NoClassDefFoundError`, or `NoSuchMethodError`

Inspect whether the missing class should be plugin-private or host fallback. Plugin-private classes
must be in the producer/runtime closure (or explicit `@X2cPluginBase.include`). Host fallback classes
must exist in the installed host version, remain public/kept, and preserve method descriptors.
Never solve this by fat-jar packaging all host dependencies.

### Duplicate plugin/module identity

Every simultaneously installed plugin needs a unique stable `pluginId` and generated package. A
loaded ID cannot be hot-replaced. Increment the signed version for changed bytes and restart the
process. Duplicate generated module registration should remain a hard failure.

### `Unsupported Activity API on a plugin Activity` / `overrides ..., which the host container never forwards`

The plugin delegate is never attached by the framework, so only Activity APIs in the proxy table
(`activity-compiler/.../plugin-activity-api.txt`) are allowed. Use a listed callback or API, call
`X2C.frameworkActivity(activity).xxx(...)` when running the API on the host container is correct, or add the
API to the table together with PluginActivity/PluginContainerActivity support (runtime ABI bump).
A runtime `x2c.activity.unsupported_api` event means a helper received the plugin delegate through an
`Activity`-typed parameter and the call ran on the host container instead; confirm that is correct,
pass `X2C.frameworkActivity(activity)` explicitly, or use a supported API.

### `uses resource names that do not exist`

Packaging checks every constant name passed to `X2cResources`. IDs, layouts, plurals and images must be
declared by the plugin; other types must exist in each `R.txt` listed in `x2c.hostResourceFiles` (without a
list they are only reported as unverified). Fix the name, guard optional resources with
`hasResource`/`findIdentifier`, and use `x2c.ignoredResourceNames` (`type/name`) only for verified exceptions.
`resource-references.json` lists what the host must provide.

### `depends on Java 8 interface desugaring of host-owned interfaces`

The host APK and the plugin DEX are desugared separately; with a host minSdk below 24 the host moves
default/static interface bodies into synthetic companions that the plugin cannot rely on. Implement
every default method of host interfaces explicitly in plugin classes, replace lambdas/method
references for such interfaces with classes, and avoid host interface static or `Interface.super`
calls. Do not add the host classpath to D8 as a workaround.

### Plugin Activity starts but behaves unlike a real Activity

The business object is a delegate attached to a real host container. Check the documented bridged
API, lifecycle `super` chain, constructor/field initializer access to Context, and any SDK that
requires exact Activity identity. Move identity-sensitive integration to a host adapter. Do not cast
the delegate/context into an unrelated host Activity.

### Normal Activity uses the wrong theme

Inspect the final merged host Manifest, not the library source Manifest alone. Android applies the
Activity declaration's `android:theme`; only an Activity without that attribute inherits the
application theme. Check flavor/source-set selection and higher-priority manifest overrides.
`@X2cPluginActivity.themeKey` and `PluginHostConfig` do not participate in native normal Activity
creation, even when the same host APK also loads dynamic plugins.

### Plugin Activity theme is missing or rejected

Inspect `activities.json` for the exact `themeKey` and `windowProfile`, then inspect the one process-wide
`PluginHostConfig` built before plugin installation. Plugin Manifest theme declarations are
intentionally ignored and business component declarations there are rejected. For a non-empty key,
register an exact host mapping; for an empty key, register a default theme. A name-based style must
exist in the host package and survive shrinking. A Style classified as Translucent requires
`PluginWindowProfile.TRANSLUCENT`; Opaque requires the default/explicit Opaque profile. Floating,
NoDisplay, ActionBar, or qualifier variants that change the fixed profile fail closed. Do not work
around a mismatch with business-side `setTheme()` because the framework chooses translucency from
the Manifest container before delegate `onCreate`; such a call is ignored and reported as
`x2c.plugin.activity.theme` / `THEME_REJECTED`.

### Process death loses navigation/state

Android may recreate a Manifest container after the process and plugin registries are gone. The host
must install the selected verified payload and component registry before restoring plugin routes,
persist only versioned/validated route state, and fall back safely when that payload is unavailable.
Treat this as a host startup protocol, not an Activity-only callback fix.

Runtime safeguards (not a substitute for the startup protocol): a recreated container whose plugin
or Activity is unavailable logs `X2cPluginContainer` and finishes instead of crash-looping; a
restarted Service container without a route logs `X2cPluginService` and stops; singleTask and
singleInstance slot ownership is persisted so dormant tasks are not reassigned; a reused container
that receives another target's `onNewIntent` relaunches that target in its own container. Plugin
state is saved in a nested Bundle bound to the plugin ClassLoader.

## Delivery

### `NOT_CONFIGURED` from `X2cPluginManager.load`

The configuration result for this process has not arrived, it did not name the plugin, or a host
upgrade invalidated the timeout fallback (`HOST_VERSION_CHANGED`). Keep entrances disabled until
`applyConfig` reports `READY`; do not bypass the gate with `SignedPluginInstaller`.

### `PENDING_RESTART`

A different version of the plugin is already loaded in this process. The configured version is
staged and activates on the next cold start; in-process replacement is intentionally unsupported.

### `DOWNLOAD_*`, `DISK_QUOTA`, `DISK_SPACE`, `PAYLOAD_TOO_LARGE`

Check the `X2cMonitor` event attributes (attempts, bytes, resumedFrom). Partial files are kept and
resumed on the next `applyConfig`. Tune `PluginRepository.Config` limits per product rather than
disabling them.

## Signed install

### Signature/digest/ABI/version rejection

Do not bypass it. Compare the canonical descriptor bytes, pinned public key, payload SHA-256,
component runtime ABI, dependency-closure digest, plugin ID, and monotonic version policy. Test keys
and fixture descriptors are not production material.

### Upgrade accepted on disk but old code still runs

Expected: ClassLoader/class identity cannot be safely replaced in-process. Mark the new version for
next process, finish or restart through a controlled host flow, then verify the newly selected
descriptor before loading.
