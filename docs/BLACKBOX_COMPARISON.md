# Lifecycle, hosting and APK packaging: BlackBox vs ReClone

This document is the side-by-side reference for "why does BlackBox open an app and we do not".
Every row cites the code it is based on, on both sides. The BlackBox column refers to
`reference/NewBlackbox/Bcore` (package `top.niunaijun.blackbox`), the ReClone column to
`reclone/src/main`.

## 0. The adil question

`grep -ri adil reference/NewBlackbox` returns **nothing**. This BlackBox build does **not** host
processes with adil, and neither do we, so "BlackBox works because it uses adil and we do not" is
not the explanation.

What it does instead (`BProcessManagerService.startProcessLocked` →
`ProviderCall.callSafely(authority, "_Black_|_init_process_", …)`, line 154) is exactly our model:

| | BlackBox | ReClone |
| --- | --- | --- |
| Process source | manifest-declared proxy components, `ProxyManifest.FREE_COUNT = 50` slots named `<host>:p<N>` | generated `:virtual-components` pool, `virtualSlotCount = 24` slots named `<host>:guestN` |
| Spawn | `startProcessLocked` → `ProviderCall.callSafely(... "_Black_|_init_process_" ...)` reaches `ProxyContentProvider` in the target process, which returns the guest `BActivityThread` binder | `BinderProcessAllocator.allocate` → `context.startService(GuestProxyServiceN)`; `GuestProcessService.onStartCommand` registers `IGuestProcess.Stub` via `EngineBinderRegistry` |
| Identity | `bpid` (proxy index) + `ProcessRecord` | pool index (`slot`) + `ProcessSlot` — one identity only (see `AGENTS.md`) |
| Death handling | `IBinder.linkToDeath` on the guest thread, `initLock` timeout | `EngineBinderRegistry` death recipient → `LaunchCoordinator.onGuestDetached` |
| `/proc/self/cmdline` | rewritten from `BEnvironment.getProcDir(pid)/cmdline` | rewritten from `<data>/proc/cmdline` via `NativeCore.setProcRedirects` |

adil (the Android Dynamic Intermediate Layer) was a *dependency of older BCore releases*; what it
used to contribute — the file-redirect manager and the virtual system services — is now done
in-process by `IOCore` / `BlackBoxSystem`. Nothing in the hosting model depends on it.

**Conclusion:** the hosting model is not the difference. The differences are the four rows below.

## 1. Application bootstrap order

BlackBox in `BActivityThread.handleBindApplication` (lines 358-486), ReClone in
`GuestRuntime.bootstrap` (`runtime/guest/GuestRuntime.java`).

| # | BlackBox | ReClone | Verdict |
| --- | --- | --- | --- |
| 1 | `CrashHandler.create()` | *intentionally absent* — a virtualized app may install its own handler | deliberate divergence, keep |
| 2 | `getPackageInfo(..., GET_PROVIDERS)` | `getPackageArchiveInfo(apk, GET_ACTIVITIES \| GET_META_DATA)` | we do not install guest providers (documented gap) |
| 3 | hidden-API lift via `black.*` (`BR*`) before anything reflects | `NativeCore.prepareHiddenApi()` as the first statement of `bootstrap` (JNI, not `JNI_OnLoad`) | equivalent; ours is process-wide and native |
| 4 | `createPackageContext(applicationInfo)` → real `LoadedApk` from the proxy `ContextImpl` | `GuestContext` (custom `ContextWrapper`) + `ContextHook` writing `LoadedApk.mClassLoader` | **different**: we never give the framework a `LoadedApk` for the guest package, we swap the classloader in the proxy's `LoadedApk` |
| 5 | `LoadedApk._set_mSecurityViolation(false)`, `_set_mApplicationInfo(ai)` | `ContextHook` sets `mSecurityViolation=false`; `mApplicationInfo` is **not** replaced | gap: framework-visible `ApplicationInfo` still describes the host |
| 6 | `WebView.setDataDirectorySuffix(userId:pkg:process)` (line 392) | *nothing* | **fixed in this change** — see §5 |
| 7 | `VirtualRuntime.setupRuntime(...)` (process name spoofing) | guest process already has its own `:guestN` name | equivalent |
| 8 | `BRVMRuntime.setTargetSdkVersion(ai.targetSdkVersion)` | *nothing* | gap: `targetSdkVersion` stays the host's; runtime behaviour for the guest is the host's |
| 9 | `NativeCore.init` + `IOCore.get().enableRedirect(packageContext)` | `applyNativeIsolation(...)` → `NativeCore.installIoHooks()` | equivalent placement (before guest code), different rule set — see §3 |
| 10 | `mBoundApplication` fields rewritten (`appInfo`, `info`, `processName`, `providers`) | *nothing* | gap: `ActivityThread.mBoundApplication.info` is still the proxy package |
| 11 | `BRLoadedApk.makeApplication(false, null)` — framework creates the `Application`, so `attachBaseContext` + `onCreate` + `LoadedApk` bookkeeping happen exactly once | `createApplication`: `newInstance()` + `ContextWrapper.attachBaseContext(guestContext)` + `onCreate()` by hand (`GuestRuntime:485`) | **different**: no `LoadedApk` bookkeeping, no `mInitialApplication`, and `ContextWrapper.attachBaseContext` only fills `mBase`, never calling `Application.attachBaseContext`'s overrides correctly on all releases |
| 12 | `mInitialApplication` published, `ContextCompat.fix` | not published | gap (matters for `getApplication()`, `registerActivityLifecycleCallbacks`) |
| 13 | providers installed, then `AppInstrumentation.callApplicationOnCreate` | providers not installed | gap |

Steps 5, 8, 10, 11 and 12 are the ones that make a real app misbehave *after* the first activity
appears: code that calls `getApplicationInfo()`, `getApplicationContext()`,
`registerActivityLifecycleCallbacks`, `getPackageManager().getPackageInfo(getPackageName())`
or `Build`-dependent runtime checks sees the **host's** metadata.

## 2. ActivityThread / LoadedApk / Instrumentation injection

| | BlackBox | ReClone |
| --- | --- | --- |
| Mechanism | hidden-API reflection wrappers generated by `compiler/` (`BR*`), e.g. `BRActivityThread.get(mainThread)._set_mInstrumentation(...)` | **native first**: `NativeActivityThreadFallback` → `ActivityThreadFallback.cpp` writes `mH.mCallback` / `mInstrumentation` through JNI after the hidden-API lift; Java reflection (`HandlerCallbackHook`, `InstrumentationHook`) is the fallback |
| Instrumentation | `AppInstrumentation` (delegate + `BInstrumentation`) | `GuestInstrumentation` |
| Launch rewrite | `HCallbackProxy` / `IActivityTaskManagerProxy` rewrite the proxy component to the guest activity | `HandlerCallbackHook` (`LAUNCH_ACTIVITY` / `EXECUTE_TRANSACTION` + `LaunchActivityItem`) → `LaunchRewriter` |
| Guest activity creation | `Instrumentation.newActivity` with the guest classloader, resources fixed per activity | `GuestInstrumentation.newActivity` + `applyGuestConfiguration` |

Both put the *same* `Instrumentation` instance in place; ours can use JNI where reflection is
refused, which is the stronger position on hardened devices.

## 3. Storage isolation

| | BlackBox | ReClone |
| --- | --- | --- |
| Engine | `IOCore.enableRedirect(context)` → native `IO.cpp` / `FileSystemHook` / `UnixFileSystemHook` (Java `java.io` + libc) | `NativeCore.installIoHooks()` → `IOUniformer.cpp` (libc only: `open/openat/fopen/stat/access/rename/mkdir/opendir/statfs/...`) |
| Enabled | inside `handleBindApplication`, before `makeApplication` | inside `bootstrap`, before the classloader and any guest code |
| Guest data dir | `blackbox/data/user/<uid>/<pkg>` — also assigned to `ApplicationInfo.dataDir` in `PackageManagerCompat:300` | old: `<files>/engine-files/engine-virtual/<uid>/<pkg>/data`; **now: `virtual/users/<uid>/<pkg>`**, assigned to `ApplicationInfo.dataDir` in `VirtualPackageLayout.dataDir` |
| Device-protected | `BEnvironment.getDeDataDir` → `data/user_de/<uid>/<pkg>` | not modelled (now created, see §4) |
| External | `BEnvironment.getExternalUserDir` → `<external>/blackbox/storage/emulated/<uid>/Android/{data,obb}/<pkg>` | `<external>/virtual/<uid>/storage/emulated/<n>/Android/{data,obb}/<pkg>` — the guest's own path kept verbatim below `virtual/<uid>/`; every alias (`/sdcard`, `/mnt/sdcard`, `/storage/self/primary`, the real emulated user) maps to that single target |
| Whitelist | host paths excluded inside the hook | `NativeCore.addIoWhitelist(host files/cache/codePath)` |

The important ordering property — *the redirect is live before any guest bytecode runs* — is
already correct in ReClone. The path set is what differed; that is fixed below.

## 4. On-disk packaging

BlackBox (`core/env/BEnvironment.java`, `core/system/pm/installer/*`):

```
<host data>/blackbox/
  system/                        user.conf, accounts.conf, uid.conf, ...
  proc/<pid>/cmdline            per-process spoofed cmdline
  cache/                        temp APKs, junit.apk, empty.apk
  data/app/<pkg>/base.apk       CopyExecutor: copy/rename + setReadOnly()
  data/app/<pkg>/lib/*.so       NativeUtils.copyNativeLib(...)
  data/app/<pkg>/package.conf   BPackageSettings
  data/user/<uid>/<pkg>/{files,cache,lib,databases}
  data/user_de/<uid>/<pkg>
```

ReClone before this change:

```
<files>/engine-files/engine-virtual/<uid>/<pkg>/{base.apk, data, files, cache, databases, lib}
```

Differences that matter: BlackBox separates the **app** (shared by all users) from the **user
data**, so a second user or a reinstall of the same package does not disturb the other, and the
data dir has the exact shape an app expects (`files/`, `cache/`, `databases/`, `lib/`,
`shared_prefs/`). ReClone's flat directory put everything next to the APK and named the data dir
`data`, which is *not* what `Context.getFilesDir()` style paths look like.

`VirtualPackageLayout` now mirrors `BEnvironment` (see §5), including `package.conf`, and the
installer migrates existing installs into it on first use.

Note BlackBox has **no split directory and no split support at all**: `CopyExecutor` copies one
`base.apk` and `NativeUtils.copyNativeLib` only reads that APK. Modern Play-distributed apps are
almost always split (`base` + `config.arm64_v8a` + `config.xxhdpi` + language packs), which is one
of the reasons such apps fail inside BlackBox. ReClone now handles them explicitly (§5).

## 5. What this change fixes

| Defect | Symptom inside the guest | Fix |
| --- | --- | --- |
| Split APKs were never copied or loaded | `Resources$NotFoundException` for a resource that lives in `split_config.*`, `ClassNotFoundException` for a class in a feature split, missing `.so` for ABI splits (the libraries live in `split_config.arm64_v8a.apk`) | `VirtualPackageInstaller` copies base + splits, extracts libs from both, records `splitApkPaths`/`splitNames`; `GuestRuntime` builds the `PathClassLoader` dex path and calls `AssetManager.addAssetPath` for every split |
| `WebView` data directory was shared with the host | hard crash `Using WebView from more than one process at once with the same data directory is not supported` on the first page load in `:guestN` | `WebView.setDataDirectorySuffix("<uid>:<pkg>:<process>")` (API 28+) before the guest `Application` is created — the same call BlackBox makes at `BActivityThread:392` |
| `ApplicationInfo.dataDir`/`deviceProtectedDataDir` pointed at the host sandbox | apps comparing `getDataDir()` with their own expectation, or using `createDeviceProtectedStorageContext()`, read or write the host's files | both fields are set to the new per-user guest directories |
| Layout did not look like an installed package | `getFilesDir().getParentFile()`-based code (many SDKs) escaped the sandbox shape | `blackbox/data/user/<uid>/<pkg>/{files,cache,databases,lib}` exactly as `BEnvironment` |
| Guest lines could be lost entirely | abstract-namespace `LocalSocket` `bind` failure silently dropped every `:guestN` line | logcat transport (`LogcatPoller`) with a tag whitelist (`TagFilter`) |

Still not implemented (tracked, not silently dropped): guest **services**, **content providers**
and **receivers** are not dispatched; `mBoundApplication`/`mInitialApplication` are not replaced,
so `Application.getApplicationInfo()` still reports the host's `ApplicationInfo`;
`VMRuntime.setTargetSdkVersion` is not applied for the guest.
