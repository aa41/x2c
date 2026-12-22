# Capabilities and boundaries

Use this reference when explaining whether a resource, layout, custom View, or component is
supported. The generated `report.json` for the exact version/module remains stronger evidence than
this summary.

## Resource model

Supported generated data:

- string, literal color, boolean, integer, dimension, fraction;
- string/integer/typed arrays and explicit plural quantity data;
- `<item type="id">` and synthetic layout/View IDs;
- `res/color` selectors with states, alpha, and default-last behavior;
- rectangle/oval/line/ring shapes with solid/gradient, per-corner radius, stroke/dash, size, and
  padding;
- drawable selector, layer-list, inset, clip, scale, rotate, and level-list composition when every
  child is synchronously representable;
- plugin bitmap metadata through immutable CDN locks; normal-mode local bitmap resources.

Plugin mode supports view `style="@style/..."` and `android:textAppearance="@style/..."` (inlined at build
time from plugin styles with `android:` items only; explicit > style > textAppearance), framework theme
attributes `?android:attr/...` (resolved from the Context theme at runtime, failing if undefined) and
`<ripple>` drawables. It intentionally rejects plugin-owned qualifiers, Activity themes,
styleable/custom `?attr/`, styles extending framework/AppCompat/host styles, vector, nine-patch,
animated drawable, Data/View Binding, `<merge>`, resource overlay, raw/XML resources, public
Android `R`, and arbitrary dynamic resource APIs. Normal mode with native resources may use normal
Android capabilities when `x2cEnable=false`; do not claim the XML-to-Java compiler implemented them.

## Layout and View model

Common View properties include ID, dimensions, weight/gravity/margins/padding, background/tint/
foreground, visibility and interaction flags, content metadata/tag/tooltip/transition, alpha,
elevation/transforms, minimum size, layout direction, over-scroll, scrollbar flags, and common
accessibility fields.

Local `<include>` elements are expanded at compile time. `id` and `visibility` override the included
root; LayoutParams replace the included set only when the include site supplies both width and
height. Other View attributes stay owned by the included layout, matching `LayoutInflater`. Every
include-site attribute is still validated; unknown namespaces, attributes, and misspellings fail the build.
Generated roots use the actual `inflate` parent through `ParentAwareLayoutFactory`. Framework and
declared custom-container LayoutParams preserve root margins, gravity, rules, weights, and typed
`app:layout_*` values. Legacy generated plugins remain compatible through `LayoutFactory` fallback;
an unknown custom parent fails closed only when the root needs a parent-specific contract.

Typed families include:

- TextView/EditText/Button: text/hint/colors, lines, typeface style, ellipsize, input/IME fields,
  compound drawables and drawable padding. Plugin CDN bitmaps are rejected for this synchronous API;
  normal-mode local bitmaps resolve through Android Resources;
- ImageView/ImageButton: source, scale type, tint;
- CompoundButton, ProgressBar, SeekBar, RatingBar and common picker/switch controls;
- 53 registered framework View/ViewGroup tags in the current baseline.

Static-child containers include LinearLayout, FrameLayout, RelativeLayout, GridLayout,
TableLayout/TableRow, RadioGroup, vertical/horizontal ScrollView, ViewAnimator family, Toolbar,
ActionMenuView, and other explicitly registered containers. LayoutParams are generated for linear,
frame, relative rules, grid specs/spans, table columns/spans, radio, toolbar, absolute x/y, and
generic/custom contracts.

`ListView`, `GridView`, `Spinner`, and other AdapterView-style classes are valid controls but cannot
take data-item XML children. Their runtime children belong to an adapter. System composite controls
with private internal subtrees must be configured through public APIs rather than injected children.

## Custom View contract

Custom tags are explicit JSON contracts; generation uses direct Java calls, not reflection:

```json
{
  "schema": 1,
  "views": [{
    "tag": "com.example.widget.StatusView",
    "frameworkBase": "TextView",
    "constructor": "CONTEXT_ATTRS_DEF_STYLE",
    "attributes": [
      {"name": "label", "setter": "setLabel", "type": "STRING"},
      {"name": "accent", "setter": "setAccent", "type": "COLOR"}
    ]
  }]
}
```

Constructors are `CONTEXT`, `CONTEXT_ATTRS`, or `CONTEXT_ATTRS_DEF_STYLE`. The latter two receive a
null `AttributeSet`; custom values are applied afterward through declared public setters/fields.
This does not reproduce plugin theme/styleable/defStyle parsing. Plugin Activities may select a
real, host-packaged style through a stable `themeKey`; that is a host component contract, not
style XML-to-Java compilation.

Optional `frameworkBase` names a supported framework tag whose public attribute behavior the custom
class inherits. It preserves construction of the custom type; it does not replace or generate that
class. Do not combine `frameworkBase` with a custom `container` contract; that ambiguous combination
fails the build.

Custom ViewGroups can declare `container`, a LayoutParams class or static factory, margin support,
parent-specific typed layout setters/fields, and a children-finished hook. Any Java ViewGroup class
can be used if its public contract supports `addView(child, layoutParams)`; it is not limited to
LinearLayout.

## Resource identity

- Plugin `R2.id`: stable `0x70xxxxxx` View identity. Valid for `setId`, `findViewById`, keyed
  `setTag`, and LayoutParams relations. It is not a host resource-table entry.
- Other plugin R2 namespaces: stable generated identities used internally by the module/provider.
- Normal mode: names resolve to the final merged application resource IDs and are cached.
- Multiple plugins: each physical payload uses an independent ClassLoader and generated package;
  resource handles remain module-scoped. Never use an ambiguous old int-only API across modules.

## Android components

Activity themes follow the component creation model, not the XML-to-Java resource model. Normal
Activities are framework components and use the merged Manifest's Activity theme, falling back to
the application theme. Plugin Activities are delegates: `@X2cPluginActivity.themeKey` maps to a
real host-packaged style, while `windowProfile` selects an Opaque or Translucent fixed Manifest
container before creation. Plugin Manifest themes are neither packaged nor consulted. Host-native
Styles can be registered directly when their resolved structure matches the declared profile.

- Activity: Opaque and Translucent profiles across standard, singleTop, singleTask, and
  singleInstance. Activity APIs are governed by a proxy table: forwarded callbacks (lifecycle,
  result, permission, input/key, window attach, multi-window/PiP, menus, `finish()`), APIs that run
  on the host container (predictive back dispatcher, permission rationale, IntentSender results,
  show-when-locked, transitions, ...), and explicit denials. Anything outside the table fails the
  build; see plugin-mode.md "Activity API rules".
- Service: started and bound service flow plus foreground/self-stop bridges; 8 Services in use at once, process-wide.
- BroadcastReceiver: explicit normal/ordered routing, result state, abort state, and `goAsync`.
- ContentProvider: virtual authority with supported CRUD, call, batch, observer, and file routes;
  caller-identity and ProviderClient APIs outside the protocol fail closed.

The component runtime uses one fixed reflected registry bootstrap, then generated direct
constructors and routing. Describe it as “zero per-component creation reflection,” not absolute zero
reflection. AndroidX/AppCompat/FragmentActivity/Material component inheritance is not yet supported.

## Runtime boundaries not caught at build time

State these during planning; they compile but behave differently from native Android:

- Configuration changes recreate plugin Activities by default, like native Activities without
  `android:configChanges`. Video, WebView and game screens declare
  `@X2cPluginActivity(configChanges = {ORIENTATION, SCREEN_SIZE, ...})` to receive
  `onConfigurationChanged` instead; undeclared changes still recreate. Other per-Activity manifest
  attributes (`windowSoftInputMode`, `taskAffinity`, `excludeFromRecents`) cannot be declared; set
  soft-input mode and orientation at runtime.
- Policy: plugin pages must not call third-party SDKs (analytics, payment, login, share, push,
  ads). The host wraps each needed capability in its own interface that plugins call with
  `compileOnly`; the host implementation owns SDK initialization and Activity handling. A plugin
  Activity's `getComponentName()` is not a manifest component and it is not an
  AppCompat/FragmentActivity, so SDK assumptions do not hold there.
- By design plugins are not cold-start entry points: notifications, widgets, deep links and
  `PendingIntent`s target host pages, which route into plugins once they are loaded. A plugin
  container restored before loading finishes; Recents restore after process death returns to host
  UI without the plugin's saved state.
- Plugin-first class loading: a library packaged in both host and plugin yields two copies with
  separate static state (SDK singletons look "uninitialized"). Shared SDKs and usually Kotlin stdlib
  are host-provided and `compileOnly` in the plugin.
- Plugin D8 performs no core-library desugaring; `java.time` and similar APIs crash below API 26
  even when the host enables coreLibraryDesugaring. This is not detected at build time.
- The plugin store has only in-process locking: initialize `X2cPluginManager` and apply
  configuration in the main process only.
- `load()` verifies the full payload digest and creates the ClassLoader on the main thread; payload
  size directly affects first-open latency.
- Downloads run only while the process is alive and have no network-type policy; the host decides
  when to call `applyConfig`.
- No resource qualifiers means no resource-driven dark mode, localization or density variants in
  plugin UI; choose resources in code or keep such screens in the host.
- One pinned publisher key and unencrypted payloads: key compromise requires a host release.

Verified so far on two physical devices only (LG LM-V600; OPPO, API 37); the LayoutInflater
differential harness exists but has not yet run on a device; no R8-enabled host fixture or specific
hardening product has been verified. Report these as "not verified" rather than implying coverage.

## Compatibility claim

The build plugin supports the tested public API range AGP 3.5.x–8.x. Gradle/JDK requirements still
follow the selected AGP version. AGP 9+, every OEM/hardening product, all process-death state, and all
Android APIs are not implied by that build matrix.
