# Virtual app engine — architecture

This document describes how ReClone runs a virtual application, where the boundaries are, and
which parts of the reference implementation (`reference/NewBlackbox`) each piece follows.

## Why the engine is native-first

Three requirements cannot be met from Java:

| Requirement | Why Java is not enough | Where it lives |
| --- | --- | --- |
| Hidden-API exemption | ART evaluates hidden-API policy against the **caller's domain**. A Java caller is always in the "application" domain, so `VMRuntime.setHiddenApiExemptions` is refused or ignored. Called from JNI, the platform entry point is reachable and the exemption applies process-wide. It must run from a normal JNI call as the first step of `GuestRuntime.bootstrap` — **not** from `JNI_OnLoad`, which deadlocks inside ART. The JNI invocation is tried before resolving a release-specific ART symbol; breadcrumbs in `HiddenApi.cpp` identify which step a native crash occurred in. The ART symbol is found with Bcore's vendored SandHook `ElfImg`, never `DobbySymbolResolver`. | `src/main/cpp/HiddenApi.cpp`, `src/main/cpp/JniBridge.cpp`, `src/main/cpp/third_party/sandhook/` |
| Storage isolation | `java.io`, SQLite, `SharedPreferences`, native `fopen` and every NDK library funnel through libc. Patching only the Java layer leaves native consumers unisolated. | `src/main/cpp/IOUniformer.cpp` |
| Guest native libraries | A virtual APK's `.so` files load only if `Runtime.nativeLoad` is pointed at that package's extracted `lib/<abi>` directory. | `src/main/cpp/NativeLoadHook.cpp` |
| Guest manifest | `getPackageArchiveInfo` drops parts of the declaration the runtime needs, so the guest APK's binary `AndroidManifest.xml` is parsed directly into `GuestManifest` — package, activity `<meta-data>`, cleartext / legacy-storage flags and launcher filters. | `src/main/java/io/reclone/engine/install/AxmlParser.java`, `GuestManifest.java` |

The Java layer (`io.reclone.engine.hook`, `io.reclone.engine.runtime.guest`) builds on top of that
core. It never assumes a capability exists: `NativeCore` reports `OK` / `PARTIAL` / `UNAVAILABLE`
and the engine keeps running in a degraded, clearly reported mode instead of crashing.

`libreclone.so` is loaded through `NativeCore.load()`, which catches every failure. If the library
is missing or a hook cannot be installed, the process still starts.

Symbol resolution mirrors Bcore exactly: `SandHook::ElfImg` (vendored under
`third_party/sandhook`) parses `/proc/self/maps` and the on-disk ELF for `libart.so`, while `xdl`
(vendored under `third_party/xdl`) resolves symbols in already-loaded libraries such as libc.
Bcore has no `xhook`; `xdl` is from the same hexhacking family. Dobby remains only the inline-hook
backend — using `DobbySymbolResolver` for an address that was later called crashed the guest with
`SEGV_MAPERR`.

## Launch sequence

1. **Reserve** — `LaunchCoordinator.prepare()` validates the installed copy, reserves a
   `LaunchSession` (one live session per package) and allocates a free `:guestN` slot.
2. **Spawn** — the host starts `GuestProxyServiceN`, which the platform instantiates *in*
   `:guestN`. The launch payload (package, APK path, user, slot, token) travels on that intent, so a
   guest can never be pointed at another package's APK by a later call.
3. **Bootstrap** — `GuestRuntime.bootstrap()` runs inside the guest process, in this order:
   hidden-API exemption → storage rules and libc hooks → classloader, resources, guest context →
   hooks → guest `Application.onCreate()`. The order is deliberate: a guest `Application` that
   touches a file or loads a `.so` must already be isolated.
4. **Launch screen** — `LaunchActivity` (Java, framework widgets) shows the icon, the app name and
   an indeterminate ring while steps 1–3 happen.
5. **Hand-off** — the host starts `GuestProxyActivityN`, which genuinely lives in `:guestN`, so the
   system reuses the already-prepared process.
6. **Rewrite** — `HandlerCallbackHook` intercepts `LAUNCH_ACTIVITY` (pre-P) or
   `EXECUTE_TRANSACTION` + `LaunchActivityItem` (P+) and replaces the intent's component and
   `ActivityInfo` with the guest's real activity. `GuestInstrumentation` then creates that class
   with the guest classloader and applies guest resources and theme.

If step 6 fails, `ProxyActivity` finishes immediately and logs the reason instead of showing a
blank window.

## Storage isolation

`IOUniformer` inline-hooks the libc entry points that every file access passes through. The hooked
set is the whole path-taking libc surface — `open`, `openat`, `fopen`, `stat`, `lstat`,
`fstatat`, `statx`, `access`, `faccessat`, `readlink`, `readlinkat`, `opendir`, `scandir`, `mkdir`,
`mkdirat`, `rmdir`, `unlink`, `unlinkat`, `remove`, `rename`, `renameat`, `link`, `linkat`,
`symlink`, `symlinkat`, `chmod`, `fchmodat`, `chown`, `fchownat`, `lchown`, `truncate`,
`utimensat`, `statfs`, `__statfs`, `creat` (plus `stat64`/`lstat64`/`fstatat64`/`truncate64` on
32-bit) — because any entry point left unhooked is a way out of the sandbox.
A rule table maps guest-visible paths onto per-package directories:

| Guest sees | Real location |
| --- | --- |
| `/data/data/<pkg>`, `/data/user/<uid>/<pkg>` | `virtual/users/<uid>/<pkg>` |
| `/data/user_de/<uid>/<pkg>` | `virtual/users_de/<uid>/<pkg>` |
| `/data/app/<pkg>` | `virtual/apps/<pkg>` (base APK, splits and `lib/`) |
| `/storage/emulated/<n>/**` (the whole storage root) | `/storage/emulated/0/Android/data/<host>/virtual/<uid>/storage/emulated/<n>/**` |
| `/storage/emulated/0/Android/data/<pkg>` | `.../virtual/<uid>/storage/emulated/<n>/Android/data/<pkg>` |
| `/storage/emulated/0/Android/obb/<pkg>` | `.../virtual/<uid>/storage/emulated/<n>/Android/obb/<pkg>` |

The guest's own path is kept verbatim below `virtual/<uid>/`, and every alias of the storage root
(`/sdcard`, `/mnt/sdcard`, `/storage/self/primary`, `/mnt/user/<n>/primary`, `/data/media/<n>`,
`/storage/emulated/<n>`) resolves to the same target, so an app that hardcodes any of them writes to
one place. Redirecting the **root**, not only `Android/data/<pkg>`, is what makes the virtual user
directory a real sandbox: an app that opens `/sdcard/DCIM/photo.jpg` reads its own virtual copy
instead of the device's photo gallery. The sandbox roots (`DCIM`, `Pictures`, `Movies`, `Music`,
`Documents`, `Download`, `Android/{data,obb,media}`) are created up front, so a listing returns an
empty directory rather than an error.

Whitelists keep the engine itself out of the redirect: the host's files/cache/code path, the
guest's own data dirs, the APK dir, and **only the current user's** sandbox. The shared `virtual/`
root is deliberately not whitelisted, so a guest that spells out another user's sandbox path is
redirected back into its own tree.

The private shape mirrors a real install: `apps/<pkg>` holds `base.apk`, `split/<splitName>.apk`,
`lib/*.so` and `manifest.conf`; the data directories hold `files/`, `cache/`, `databases/` and
`lib/`. That matters because app code reasons about those paths
(`getFilesDir().getParentFile()`, `ApplicationInfo.dataDir`) and because the app directory is shared
between virtual users while the data directories are per user. Builds before the rename used
`blackbox/data/{app,user,user_de}` and `package.conf`; `migrateFromBlackBoxTree` moves them once and
`readConf()` still reads the old file name.

Rules are longest-prefix-wins, only apply to absolute paths, and never touch host-owned paths
(explicit whitelist). `/proc/self/maps` and `/proc/self/cmdline` are redirected to sanitised copies
so a guest cannot trivially read host mappings or the host's command line. Unmatched paths pass
through untouched, so the host keeps normal access.

## Hooks

| Hook | Purpose |
| --- | --- |
| `ContextHook` | Points `LoadedApk.mClassLoader` at the guest APK, clears `mSecurityViolation`. |
| `InstrumentationHook` | Installs `GuestInstrumentation` (guest classloader, resources, theme, permission interception). |
| `HandlerCallbackHook` | Rewrites a proxy launch into the guest activity, per API level. |
| `PackageManagerHook`, `ActivityManagerHook`, `AppOpsHook` | Serve guest permission checks from the host's decision store. |

Hooks are independent: `HookManager` attempts each one and records failures, so a change in one
Android release degrades one capability instead of breaking the launch.

### ActivityThread: Java first, native fallback

`ActivityThread` is the one place where Java reflection is routinely refused: `mH` and
`mInstrumentation` are hidden members, and on a hardened device the reflective lookup fails even
though the process is healthy. Losing those two fields means the guest activity never replaces the
proxy, so the app appears not to start.

Installation therefore runs in two passes:

1. **Java** — `HandlerCallbackHook` sets a `Handler.Callback` on `mH`; `InstrumentationHook` swaps
   in `GuestInstrumentation`. Cheap, debuggable, no JNI dependency.
2. **Native** — if either step reports failure, `NativeActivityThreadFallback` calls
   `NativeCore.installActivityThreadFallback(...)`, which writes the same fields through JNI
   (`SetObjectField` on `mH` → `mCallback`, and on `mInstrumentation`). The JNI lookups succeed
   because the native side lifts the hidden-API restriction first — the reason the fallback works
   exactly where the Java path does not.

Both paths share `LaunchRewriter`, so the launch is identical whichever one installed. The fallback
reports a bit mask (1 = handler callback, 2 = instrumentation); a mask of 0 means launches will not
be rewritten and the proxy activity runs instead.

## Split APKs

A modern Play install is a set: `base.apk` plus `split_config.<abi>.apk`,
`split_config.<density>.apk` and language splits. The config splits carry resources and the ABI
split usually carries the `.so` files, so a base-only clone fails with
`Resources$NotFoundException` or `UnsatisfiedLinkError`.

The installer copies every split into `blackbox/data/app/<pkg>/split/<splitName>.apk`, records the
set in `package.conf` and in `VirtualAppInfo.splitApkPaths`/`splitNames`, and extracts native
libraries from the base **and** every split. `GuestRuntime` builds one `PathClassLoader` over the
whole set, calls `AssetManager.addAssetPath` for each split before creating `Resources`, and fills
`ApplicationInfo.splitSourceDirs`/`splitNames`. Cloning a host app copies the splits the device
already has (`ApplicationInfo.splitSourceDirs`); `InstallSource.ApkUri` accepts `splitUris`.

## Diagnostics

The engine log is in memory only (`LogStore`, a 4000-line ring) and the transport is **logcat**:
every process prints into logcat under the single tag `RCL` as `label|tag|message`, the host
appends its own lines to the store directly, and `LogcatPoller` (a `HandlerThread` re-posting a
~600 ms dump) reads that tag back and merges the `:guestN` lines. logcat already restricts an app
to entries written by its own UID, and every guest process shares the host UID, so no permission
and no IPC of our own is involved. A failed poll degrades to "engine lines only" and is reported in
`Log.describe()`, never as an exception.

`TagFilter` is the whitelist: `RCL` is always collected, and further tags are added with
`Log.watchTag("SomeTag")` (a trailing `*` is a prefix match). That is how a virtualized app's own
logcat output becomes visible in the Debug tab without capturing the device log.

A native line reaches the same path through `reclone::logLine` → `NativeLog.java` →
`Log.println`, never through `__android_log_print` directly.

## Permissions

Guest permission requests are intercepted in `GuestInstrumentation.execStartActivity` (the
framework's own `ACTION_REQUEST_PERMISSIONS` intent), forwarded to the host, and shown with the
platform dialog by `PermissionActivity`. Results are returned by session token and delivered
through the standard `onRequestPermissionsResult` path.

**Deliberate divergence from the reference:** BCore answers permission checks with unconditional
grants for audio, storage and notification permissions. That bypasses Android's security model, so
ReClone does not do it: a denial stays a denial, and a permission the host never declared is
reported as denied rather than granted.

## Component generation

`:virtual-components` generates, from the single `virtualSlotCount` property (default 4):

- `GuestProxyActivityN`, `GuestProxyServiceN`, `GuestProxyProviderN`, `GuestProxyReceiverN`
- a manifest declaring them in `android:process=":guestN"` with per-slot provider authorities

Both come from the same renderer, so they cannot drift. Generation runs at configuration time
because AGP reads source sets and the manifest while configuring. `verifyVirtualComponents`
re-renders into a scratch directory and compares, and runs as part of `check`.

The engine addresses these classes by name only (`VirtualComponentCatalog`), so `:reclone` has no
dependency on `:virtual-components` and there is no cycle.

A build-time script that patched `app/src/main/AndroidManifest.xml` (Option B) was rejected: it
mutates tracked sources, conflicts with the manifest merger, and creates merge conflicts.

## Native build

- Vendored backend: **Dobby** (Apache-2.0) as a prebuilt static library, the same inline-hook
  backend BCore uses. `HookEngine` wraps it so the rest of the engine never calls Dobby directly.
- ABIs: `arm64-v8a`, `armeabi-v7a` — exactly the ABIs with a vendored prebuilt. `abiFilters` and
  `third_party/dobby` are kept in sync by `tools/verify_static.sh`; adding an ABI requires a Dobby
  build for it.
- NDK `26.3.11579264`, CMake `3.22.1`, `-fvisibility=hidden -fno-exceptions -fno-rtti -O2`.

## Hidden-API exemption

- Two mechanisms, in an order that depends on the platform: the **native** path
  (`src/main/cpp/HiddenApi.cpp`) calls `VMRuntime.setHiddenApiExemptions` through JNI and then
  through ART's exported symbol, and the **Unsafe** path (`HiddenApiBypass.java`) reads the class's
  raw `ArtMethod` array. Below API 30 the native path goes first; from API 30 it is a known dead end
  (JNI `GetMethodID` is itself filtered, and libart ships stripped in the ART APEX), so the Unsafe
  path goes first and the native attempt is skipped as a first step.
- Technique from LSPosed's `HiddenApiBypass` (Apache-2.0), reimplemented without the compile-time
  `sun.misc.Unsafe` / `VMRuntime` stubs so nothing shadows a platform class.
- The field offsets are derived from **mirror classes** that repeat ART's declarations in order, not
  hardcoded. `consumer-rules.pro` must keep them: if R8 reorders `Mirrors$*`, the derived offsets
  point at the wrong slots and the `Unsafe` writes corrupt the heap instead of failing cleanly.
- `Reflector.findMethod` / `findMethodByCount` fall back to the bypass walk when ordinary lookup
  finds nothing, so hooks still resolve hidden members on devices where every exemption path is
  refused.

## What is not implemented

- Guest **services**, **content providers** and **broadcast receivers** are not dispatched yet.
  The proxy components exist so the process namespace and the component table are in place, but
  only activities are launched into the guest.
- Guest `ContentProvider`s declared in a virtual APK are not installed.
- `ActivityThread.mBoundApplication` and `mInitialApplication` are not replaced, and
  `LoadedApk.mApplicationInfo` still describes the host: an app that calls
  `getApplicationInfo()`/`getPackageManager().getPackageInfo(getPackageName())` sees the host's
  metadata. BlackBox rewrites both (`BActivityThread.handleBindApplication`); see
  `docs/BLACKBOX_COMPARISON.md` §1 rows 5/10/11/12.
- `VMRuntime.setTargetSdkVersion` is not applied for the guest, so runtime behaviour follows the
  host's `targetSdkVersion`.
- Multi-user virtual profiles beyond user id 0 are modelled but not exercised.
- Native libraries that depend on a specific load order or on `System.loadLibrary` from a
  secondary classloader may still fail; `nativeLoad` redirection covers the common case.
