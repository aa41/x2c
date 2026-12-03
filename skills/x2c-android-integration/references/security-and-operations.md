# Security and operations

Read this reference for production delivery, signing, hardening SDKs, shared host APIs, shrinkers,
or updates. The fixture's embedded private key is test-only and must never be copied.

## Trust boundary

A dynamically delivered DEX executes with the host application's UID and permissions. Encryption
protects confidentiality only while the file is stored or transported; decryption necessarily
exposes executable bytes to the app process. It does not establish trust by itself.

Before any ClassLoader sees the payload:

1. download over an authenticated transport into app-private staging storage;
2. parse a canonical descriptor with strict size/format limits;
3. verify the pinned publisher signature;
4. verify plugin ID, version code/name, runtime ABI, dependency-closure digest, and payload SHA-256;
5. reject downgrade and same-version content replacement;
6. atomically place the verified file in a private location and make it read-only;
7. create the ClassLoader only after every check succeeds.

Keep production private keys in an external signer/HSM or tightly scoped CI secret. The APK contains
only current/next public keys and an explicit rotation policy. Server catalog controls are defense
in depth, not a replacement for local cryptographic verification.

## ClassLoader ownership

`PluginClassLoader` is plugin-first for plugin/business/third-party classes and falls back to the
host loader on misses. Android/Java and all X2C runtime/API/base/loader packages are forced
parent-first. This preserves one runtime registry and one set of component protocol types.

Consequences:

- a plugin can call public host classes visible to the parent; there is no mandatory host API
  allowlist in the ClassLoader;
- the host still needs a deliberately stable facade for long-lived server-delivered plugins;
- if the same business FQCN is packaged in the plugin, the plugin copy wins and has separate class
  identity/static state;
- public method descriptors crossing loaders must use types owned consistently by the parent or a
  documented bridge;
- missing/changed host dependencies surface as normal linkage errors and should be prevented by
  catalog compatibility gates and ABI tests.

Host shrinking cannot see future plugin references. Keep public host facades, reflected generated
bootstrap/registry names, runtime containers, and any compile-only host dependencies required by
the plugin. Prefer narrow stable facades even if the host is temporarily kept broadly during early
development. The `x2c-plugin-runtime` AAR carries consumer rules for X2C runtime/API/base packages;
those rules intentionally do not keep application-specific host APIs.

## Application and hardening SDKs

Plugin Contexts intentionally return the real host `Application` from `getApplicationContext()`.
That is appropriate for process-wide SDKs and singleton ownership, but it does not turn a delegate
into the original framework Activity object.

For shell/proxy Application or a hardening SDK:

- wait until the real Application and stable host definition loader exist;
- call `X2C.init(realApplication, stableHostLoader)` once;
- initialize plugin infrastructure from an explicit host hook or a carefully ordered provider only
  if the provider runs after the loader transition;
- never infer plugin identity solely from `Class.getClassLoader() != application.getClassLoader()`;
  use the runtime's registered ownership/anchor APIs;
- test cold start, multidex, backup/restore, process restart, and the exact protected release build.

Third-party SDKs that cast `getApplicationContext()`, require a real Activity identity, install
`ActivityLifecycleCallbacks`, inspect the Manifest/package resources, use native code, or perform
class-name checks may need a host-side adapter. Initialization timing alone does not solve those
identity differences.

## Server-authoritative delivery, updates and rollback

The server configuration is the single source of truth for which plugin IDs and versions a host
version may run. The backend enforces the host-version range; the client does not second-guess it
and does not implement its own crash-loop rollback.

- Do not load a plugin before the server configuration for this launch has returned. Until then,
  plugin entry points are unavailable (show loading or host fallback UI). Only after the request's
  explicit timeout may the host apply its documented fallback, such as a locally installed version
  that the server previously confirmed for this host version, or no plugin at all.
- Install only what the configuration names: verify signature, digest, ABI and monotonic version,
  then activate in a fresh process. The runtime rejects hot unload and in-process replacement
  because framework tokens, bound services, pending broadcasts and provider calls make partial
  teardown unprovable.
- Rollback and kill switch are server actions driven by crash monitoring attributed to
  `pluginId`/`versionCode`. To roll back, re-sign the known-good payload under a new, higher
  `versionCode`; the installer rejects downgrades and same-version content changes by design. To
  disable, remove the plugin from the configuration.
- Framework-restored plugin containers (Recents, process death) whose plugin is not loaded yet are
  finished with an `X2cPluginContainer` log instead of crash-looping; users return to host UI.

`X2cPluginManager`/`PluginRepository` implement this contract (docs/PLUGIN_DELIVERY.md): resumable
downloads with connect/read/total deadlines and retries, payload size limit, disk quota and free-space
reserve, cleanup of everything the configuration no longer names, host-version-bound timeout
fallback, and `X2cMonitor` events with stable error codes for server-side rollback decisions.

Never “fix” a failed upgrade by lowering the local version check or accepting the same version code
with new bytes.

## Publishing pipeline

The publisher builds `x2cBuild<Variant>` in plugin mode, then signs one descriptor per payload. The
descriptor is exactly seven UTF-8 lines, each ending in `\n`:

```text
x2c-plugin-v2
<pluginId>
<versionCode>
<versionName>                  # [A-Za-z0-9._-]+
<runtimeAbiVersion>            # from activities.json
<dependencyClosureSha256>      # from activities.json
<sha256 of codegen-dex.jar>    # lowercase hex
```

```bash
openssl dgst -sha256 -sign publisher.pem -out signature descriptor   # SHA256withRSA
openssl rsa -in publisher.pem -pubout -outform DER | base64          # host-pinned public key
```

Inside an X2C checkout, `scripts/sign-plugin-payload.sh` performs these steps and writes a
`config-entry.json` (pluginId, versionCode, size, payloadUrl, base64 descriptor and signature,
optional entryClass) that a configuration server can return for the host's `PluginSpec.builder`.
Upload payloads to immutable, content-addressed URLs. Keep the private key in CI secrets or an
HSM-backed signer; never print it, commit it, or package it.

## Store and policy considerations

Server-delivered executable code can conflict with Google Play policy, review expectations, and
security-product behavior. Before production, obtain policy/legal review for the distribution
channel and purpose, document the allowed plugin capability surface, and maintain emergency server
disable plus host-version/API/ABI targeting. A technically valid ClassLoader design is not store
approval.
