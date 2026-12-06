# Project notes

## Build & verification

- No Android SDK, `sdkmanager` or JDK 17+ exists in the coding sandbox, and the user does not want one downloaded.
  Do **not** install or scaffold a toolchain (`platform-XX.zip`, command-line tools, JDK).
- Local verification is therefore static only: run `sh tools/verify_static.sh`
  (XML well-formedness, resource references, AIDL declarations, generated component consistency).
- The real compile gate is CI (`.github/workflows/android.yml`): `:app:assembleDebug` and
  `:app:assembleRelease`. There is deliberately no JVM unit-test job; runtime behavior is checked
  from the compiled APK's `RCL` logcat stream. Reports must never claim a local build succeeded.
- Toolchain is fixed: AGP 8.7.3, Gradle 8.9, Kotlin 1.9.24, JDK 17, compileSdk 35, minSdk 28.
- **Signing material is never committed.** `signing.properties` and `*.jks` are gitignored; CI writes
  both from repo secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
  `ANDROID_KEY_PASSWORD`) in the "Recreate signing material" step, which must stay *before* Gradle.
  `app/build.gradle` only enables the upload config when the keystore file exists (`canSign`), so a
  missing secret produces an unsigned APK rather than a broken build — check the signature step.
- `CXX5304` ("only understands SDK XML versions up to 3 but ... version 4 was encountered") is a
  **benign warning** printed by the CMake configure step. It does not fail the build and it is not
  caused by our AGP version — it still appears on AGP 8.7.3. Do not "fix" it by bumping the
  toolchain, and never treat it as the build failure when reading a CI log.
- The workflow does **not** pin SDK packages. setup-android provides the command-line tools and
  accepts the licenses; AGP installs the platform/build-tools/NDK/CMake that `build.gradle`
  declares. Do not re-add a `packages:` list — it becomes a second source of truth that drifts.
- **Kotlin block comments nest.** A glob in a comment — `docs/*.md`, `data/app/*`, `lib/*.so` — opens
  a *second* comment that needs its own `*/`, so one such line swallows the rest of the file and CI
  reports `Unclosed comment` plus a dozen unrelated `Unresolved reference`s. Never write `/` `*`
  adjacently inside a KDoc or comment; `check_source_syntax` models the nesting and fails on it.
- **ProGuard/R8 keep rules live in `reclone/consumer-rules.pro`, not `reclone/proguard-rules.pro`.**
  `:reclone`'s own release build runs with `minifyEnabled false`, so its `proguard-rules.pro` is
  inert; only the consumer rules are applied by `:app`'s minified build. `-dontoptimize`,
  `-dontshrink` and `-dontobfuscate` are **program-wide switches that take no class argument** —
  writing `-dontoptimize class X` is a parse error that fails the whole release build in
  `:app:minifyReleaseWithR8` with `Expected char '-'`. Use `-keep` (it already disables shrinking,
  optimisation and renaming for the kept members). `check_hidden_api` rejects the targeted form.

## Module layout

- `:app` — UI only. Talks to the engine exclusively through `io.reclone.engine.api.VirtualEngine`
  (wrapped by `AppRepository`). No hook/reflection/Binder internals allowed here.
- `:reclone` — engine: facade, install pipeline, launch sessions, guest runtime, hook framework,
  permissions, IPC. Packages stay under `io.reclone.engine`.
- `:virtual-components` — generated stub components (activities/services/providers/receivers) and
  their generated `AndroidManifest.xml`. Generated at configuration time from the `virtualSlotCount`
  property (`24` in `gradle.properties`, i.e. 24 of each component type); never edit
  `build/generated/**` by hand.
- Dependency direction: `:virtual-components` → `:reclone` (implementation). `:reclone` must **not**
  depend on `:virtual-components`; it addresses generated classes by name only
  (`VirtualComponentCatalog`), so there is no cycle.

## Guest runtime lifecycle & permissions

- **`sweep()` must never reap a `RUNNING` session.** It is called from `activeSessions()`, which the
  app list polls, so a running app (whose stage stops changing) looked stale: after the 30 s timeout
  the poll failed the session, released the slot and stopped the guest service — the process died
  while the user was simply looking at the host UI or returning from the app. Only launches that
  never reached `RUNNING` may time out. `check_guest_lifecycle` inspects the `sweep()` body only,
  because `LaunchStage.RUNNING` also appears in `onGuestDetached()`.
- **`GuestInstrumentation` must override every `callActivityOn*` entry point**, including the
  `(Activity, Bundle, PersistableBundle)` variants. The framework picks the 3-arg form whenever
  `r.persistentState != null`; overriding only the 2-arg one silently skipped guest resources and
  theme for those activities. `GuestInstrumentation.currentActivity()` tracks the resumed activity
  because permission results arrive long after the call that asked for them.
- **Permission requests are activity starts.** `Activity.requestPermissions` reaches
  `IActivityTaskManager.startActivity` as an `android.content.pm.action.REQUEST_PERMISSIONS` intent
  aimed at the permission controller, i.e. another UID. `GuestPermissionRequests.tryHandle` must
  consume it *before* `ActivityStartInterceptor` runs, otherwise the start crashes the guest with
  "not exported from uid" and the app never receives `onRequestPermissionsResult`. Decisions travel
  to the host on the existing `IGuestProcess` binder and back via `onPermissionResult`.
- **A permission check must never invent a denial.** `PackageManagerHook` may only answer from
  `GuestPermissionState` for permissions with an explicit per-guest decision (`isKnown`); everything
  else must delegate to the real service, which answers for the host uid — the uid the guest actually
  runs under. Returning `checkResult()` unconditionally shadowed a permission the user had already
  granted to ReClone, so guests saw `PERMISSION_DENIED` for permissions the host held. `AppOpsHook`
  already works this way (`decide()` returns null → delegate); copy that pattern.
- **The guest declares things the archive parser drops.** `getPackageArchiveInfo` does not reliably
  hand back component `<meta-data>`, and `NativeActivity` reads `android.app.lib_name` from *the
  activity's* meta-data — without it it loads `libmain.so` and dies in `onCreate` with "Unable to find
  native library main". So `AxmlParser`/`GuestManifest` parse the APK's binary `AndroidManifest.xml`
  directly, and the `getActivityInfo` hook copies the guest activity's meta-data onto the answer.
  The guest activity is reached through a host proxy, so `getActivityInfo` is called with the *proxy*
  component: `GuestActivityRegistry` records proxy → guest in `GuestInstrumentation.newActivity`, and
  that mapping is the only way back. `getActivityInfo` passes through this hook or the guest silently
  keeps the proxy's (empty) meta-data.
- **Guest service starts must never reach AMS.** The guest shares the host uid, so
  `startService`/`startForegroundService` on a guest-owned component is rejected by the real
  service ("Not allowed to start service ... not exported from uid N") and the `SecurityException`
  is thrown straight into guest code, killing the webview/app. `ServiceStartInterceptor.intercept`
  runs inside `ActivityManagerHook.invoke` before `super.invoke` and returns the requested
  `ComponentName`, so the caller sees a successful start and nothing leaves the process. Services
  are reported, not executed: there is still no service dispatcher.
- **A guest exception in a lifecycle callback kills the host process.** `GuestInstrumentation`
  wraps `callActivityOnStop` for this reason: OneSignal scheduled a `JobScheduler` job from
  `onStop`, AMS rejected it ("uid N cannot schedule job in <guest pkg>") and the uncaught
  exception took ReClone down. Real apps get their own process and die alone; reproduce that.
  `JobScheduler` itself is not virtualized yet, so guest background jobs still fail — they just no
  longer kill the process.
- **Never invent a framework override — check the reference first.** `android.app.Instrumentation`
  has no `callActivityOnActivityResult`; adding one fails `:reclone:compileDebugJavaWithJavac` with
  `method does not override or implement a method from a supertype` and stops the whole debug build.
  The real `callActivityOn*` set is Create, Destroy, NewIntent, Pause, PictureInPictureRequested,
  PostCreate, Restart, RestoreInstanceState, Resume, SaveInstanceState, Start, Stop, UserLeaving.
  Create, PostCreate, RestoreInstanceState and SaveInstanceState each have a second
  `(Activity, Bundle, PersistableBundle)` form — override both, since the framework picks the
  3-arg one whenever `r.persistentState != null`. `NewIntent` additionally has an
  `(Activity, Intent, ComponentCaller)` form on API 34+.
  Permission *results* are therefore delivered by calling `onRequestPermissionsResult` on the
  activity directly, not through an Instrumentation hook. `check_instrumentation_overrides` fails on
  any override outside that set, so a guessed name is caught before CI.

## Launch path & guest identity

- A guest has **one** identity: the component-pool index (the `:guestN` number). It is the
  `EngineBinderRegistry` key, `LaunchSpec.slot`, the intent extra the guest reads back, and
  `ProcessSlot.index`. Never add a second id — the host used to mint its own 1-based counter while
  the guest reported the 0-based index, so no registration ever matched and every launch sat out the
  full 15 s timeout before "opening anyway".
- `GuestProcessService` must accept slot 0: pool indexes are 0-based, so only a missing extra
  (`-1`) is invalid. `tools/verify_static.sh` (`check_launch_ids`) fails if either rule breaks.
- The ActivityThread hooks (`mH.mCallback`, `mInstrumentation`) are installed **natively first**
  (`NativeActivityThreadFallback` → `ActivityThreadFallback.cpp`, mask reported in the log). The
  Java reflection hooks for the same fields are hidden API and exist only as the fallback for builds
  whose native core is unavailable. `InstrumentationHook.prepare()` builds the instance the native
  side installs, so both paths put the *same* object in place.
- **The launch record stays host-identified.** `LaunchRewriter` must not put the guest package
  into the intent component or the `ActivityInfo`: the framework builds a `LoadedApk`/`ContextImpl`
  (and the activity's base context) from those, and a guest package there is what makes
  `AppOpsManager.checkPackage` reject every provider call with
  "Package `<guest>` does not belong to `<host uid>`". The guest activity class travels in the
  `GUEST_ACTIVITY` extra and `GuestInstrumentation.newActivity` instantiates it from the guest
  classloader; `GuestInstrumentation.applyGuestConfiguration` then swaps the activity's `mBase` for
  the guest `Context`, so app code sees guest paths while `getContentResolver`,
  `getOpPackageName` and `getAttributionSource` keep delegating to the host base.
- **The guest `Application` must be the one every door returns.** Guest code reaches it through
  three separate APIs, and all three have to answer with the *same* guest instance:
  `GuestContext.getApplicationContext()` (never `return this` — libraries cast the result straight to
  `Application`), `Activity.mApplication` (what `Activity.getApplication()` reads, bypassing the
  swapped base context), and `ActivityThread.mInitialApplication` + `LoadedApk.mApplication` (what
  `ActivityThread.currentApplication()` and framework-created contexts return). Leaving any of them
  on the host value crashes guest startup with `ReCloneApplication cannot be cast to <guest app
  class>` (Compose `AndroidViewModel`) or `<wrapper> cannot be cast to android.app.Application`.
  `tools/verify_static.sh` (`check_guest_application`) fails if one of the three is missing.
  Do **not** also replace `LoadedApk.mApplicationInfo`: host contexts would then report the guest
  package, and engine code reading them breaks.

## Diagnostics

- The engine log is **in memory only**. `LogStore` (bounded 4000-line ring) lives in the host
  process; `Log` feeds it from every process. There is no log file any more, so the Debug tab cannot
  show lines from an earlier session and a crash leaves nothing behind.
- The transport is **logcat**, not a socket: every process prints under the single tag `RCL` as
  `label|tag|message`, the host appends its own lines to the store directly, and `LogcatPoller`
  (a `HandlerThread` re-posting a ~600 ms `logcat -d -t 400 -s …` dump) reads the tag back and adds
  the `:guestN` lines. logcat already restricts an app to its own UID's entries and every guest
  shares the host UID, so no `INTERNET` permission and no IPC of our own is involved. Do not
  reintroduce `LocalSocket`/`ServerSocket` or a log file.
- `TagFilter` decides what is collected: `RCL` always, anything else only after
  `Log.watchTag("Tag")` (trailing `*` = prefix). `LaunchCoordinator.prepare()` watches the guest
  package name; the poller's first tick only records what is already in the buffer (no backfill).
- **Two log paths, and both must be covered.** A few engine classes still call `android.util.Log`
  with their own tag, so their lines carry no `RCL` payload. `logcat -s` only emits tags it is
  handed, and `TagFilter` only keeps tags it accepts, so such a line is invisible twice over and a
  working subsystem looks like it never ran. `LogcatPoller.ENGINE_TAGS` is the single list both
  sides consult; `check_log_tags` fails when a source file logs under a tag missing from it.
- `Log.install(context)` starts the poller in the host process only; guests just log. A failed poll
  degrades to "engine lines only" and is reported by `Log.describe()` / `Log.isPolling()`.
- The Debug tab subscribes through `VirtualEngine.observeDiagnostics` (backlog once, then each new
  line) instead of polling. `clearDiagnostics()` empties the ring and pushes an empty snapshot to
  every subscriber, so the visible log clears immediately.
- Native code logs through `reclone::logLine` (the `Log.h` macros → `NativeLog.cpp` →
  `NativeLog.java`), **never** `__android_log_print` directly: that call only reaches logcat, so a
  native failure such as a refused hidden-API field write would stay invisible without adb. The sink
  is attached by `NativeCore`'s static initializer right after JNI registration and reported by
  `NativeCore.isLogSinkAttached()`.

## Storage layout

- Virtual apps are packaged exactly like BlackBox's `BEnvironment`: `<host data>/blackbox/` with
  `data/app/<pkg>/{base.apk,split/<name>.apk,lib/,package.conf}` and
  `data/user/<uid>/<pkg>/{files,cache,databases,lib}` plus `data/user_de/<uid>/<pkg>`. The app dir is
  shared between virtual users; the data dirs are per user. `VirtualPackageLayout` is the only place
  that knows these paths — `VirtualPackageLayoutTest` and `verify_static.sh` pin them.
- Installs from before this layout (`files/engine-files/engine-virtual/<uid>/<pkg>`) are migrated by
  `ReCloneEngine.migrateLayouts()` on load; never ask the user to re-add an app instead of migrating.
- Emulated external storage is **not** in the private root: it lives in the host's app-specific
  external dir, one subtree per virtual user, and keeps the guest's own path below it —
  `/storage/emulated/0/Android/data/<host>/virtual/<uid>/storage/emulated/<n>/Android/data/<pkg>`
  (and `.../Android/obb/<pkg>`). Keeping the full path is deliberate: the mapped tree is readable on
  disk, and any cut-down variant puts `Android/data` and `Android/obb` side by side, which no tool
  understands. Every alias (`/sdcard`, `/mnt/sdcard`, `/storage/self/primary`, the device's real
  emulated user) maps to that same target — `VirtualPackageLayout.externalRules()` is the only place
  that builds them, and its test fails if one guest path gets two targets. That is what makes it real
  external storage (visible to the user, writable without a storage permission);
  `VirtualStorage.hostExternalRoot()` is the only place that resolves the host external root.
- The guest is **sandboxed to that tree**. `externalRules()` maps the whole storage root (not just
  `Android/data/<pkg>`) into the user's sandbox, so `/sdcard/DCIM/x.jpg` reads the virtual user's
  copy, never the device's real file. `IOUniformer.cpp` must hook *every* path-taking libc entry
  point (`open`, `openat`, `fopen`, `stat`/`lstat`/`fstatat`/`statx`, `access`, `readlink(at)`,
  `opendir`, `scandir`, `mkdir(at)`, `unlink(at)`, `remove`, `rename(at)`, `link(at)`, `symlink(at)`,
  `chmod`/`chown`/`utimensat`, `truncate`, `creat`): an unhooked one is a hole in the sandbox, and
  `check_storage_layout` fails if the list shrinks. Whitelists cover the host's own dirs and **only
  the current user's** sandbox — never the shared `virtual/` root, or one user could read another's.
- Virtual users: every app is keyed by `(userId, packageName)` and `data/app/<pkg>` is shared by all
  users, so deletion must go through `VirtualPackageLayout.deleteForUser()` — the APK is removed only
  once the last user of that package is gone. `deleteRecursively()` wipes every user and is only for
  a full purge. `AppRepository.activeUserId` (default `0`) is the user the UI acts as.
- **Split APKs are first class**: the installer copies every split, extracts `.so` files from the base
  *and* the splits (an ABI split is where they live), and the guest builds its `PathClassLoader` dex
  path plus `AssetManager` from the whole set, filling `ApplicationInfo.splitSourceDirs`/`splitNames`.
  A base-only install of a Play app fails with `Resources$NotFoundException`/`UnsatisfiedLinkError`.
- The guest calls `WebView.setDataDirectorySuffix("<uid>:<pkg>:<process>")` before creating the guest
  `Application`; without it the first page load in `:guestN` crashes the app ("Using WebView from
  more than one process at once with the same data directory is not supported").
- `docs/BLACKBOX_COMPARISON.md` is the side-by-side with the reference implementation; update it when
  the lifecycle, layout or split handling changes.

## UI stack (`:app`)

- `:app` is **Jetpack Compose + Material 3 only**: no Fragments, no ViewBinding, no XML layouts
  except `res/layout/activity_crash.xml`. That one layout and `CrashActivity` must stay framework
  Views — they have to inflate when ReClone's own theme/libraries are part of the crash. Never
  port them to Compose.
- Compose compiler **1.5.14** is pinned in `app/build.gradle` and pairs with Kotlin **1.9.24**.
  Changing either without the other breaks the Compose compile; there is no Kotlin 2.x plugin here.
- Compose BOM `2024.09.03` (Compose UI 1.7.3, Material3 1.3.0) needs compileSdk 35 — already set.
- `material-icons-extended` is deliberately absent (≈8 MB of classes, release has no minify).
  Use `Icons.Filled.*` from material-icons-core, or add a small vector to `res/drawable`
  (`ic_copy.xml` is one).
- The XML theme keeps `materialSwitchStyle`/`switchStyle` plus the `styles.xml` switch style even
  though the settings screen is Compose: `SettingsSwitchLayoutTest` asserts both, because any View
  switch inflated under this theme would otherwise measure with null on/off text and crash.
- App icons load through `AppIconCache` (LruCache + `Dispatchers.IO`). Never call
  `PackageManager.getApplicationIcon` from composition or a bind; that was the old grid's jank.
- One activity-scoped `AppViewModel` (StateFlow + a `SharedFlow` for snackbar messages) is passed
  into `ReCloneNavHost`. Do not create per-destination ViewModels: each would re-subscribe the
  engine callback.
- Screens live in `ui/screens`, shared composables in `ui/components`, theme in `ui/theme`.
  `AddAppActivity` must keep `EXTRA_PACKAGE_NAME` / `EXTRA_APK_URI` — `MainActivity` reads them.
- Material 3 `Text` has **no** `textIsSelectable` parameter (that is a View attribute). Wrap the
  text in `androidx.compose.foundation.text.selection.SelectionContainer` instead — that is how
  the debug log stays copyable.
- `Icons.Filled.*` are `ImageVector`, not `Painter`. Composables that take a `Painter` need
  `rememberVectorPainter(Icons.Filled.X)` at the call site, or `painterResource(...)` for
  `res/drawable` vectors.
- `Modifier.size/width/height/padding` all need their own `androidx.compose.foundation.layout.*`
  import; a missing one surfaces only at compile time (`Unresolved reference: size`).

## Pitfalls

- `android.nonTransitiveRClass=true`: `:reclone` cannot reference `:virtual-components` `R`.
- Generated component classes and the generated manifest must always come from the same slot count;
  `:virtual-components:verifyVirtualComponents` (part of `check`) enforces the pairing, and
  `tools/verify_static.sh` additionally requires at least 20 components per type, contiguous slot
  indexes, one of each type per slot, and `gradle.properties` agreeing with the generated manifest.
- Guest processes (`:guestN`) boot `GuestRuntime` from a generated content provider; hooks must be
  installed before the first activity is created. Do not move that boot into the activity.
- `SwitchCompat`/`MaterialSwitch` crash with a null `CharSequence` when `showText` resolves true and
  `textOn`/`textOff` are null. All switches must set an explicit style with `showText=false`
  (enforced by `SettingsSwitchLayoutTest`).
- Never auto-grant guest permissions to keep apps running: denials must stay denials.
- `LaunchRewriter` gives the framework a guest `ActivityInfo`, so `LoadedApk` passes the guest package to system calls that validate it against the real (host) UID. `CallingPackageRewriter` in `ActivityManagerHook` must rewrite `callingPackage`/`callerPackage` to the host package; without it `getContentProvider` fails with "does not match caller's uid" and `registerReceiverWithFeature` with "not running in process".
- A guest manifest with a network security config adds per-domain rules to a process that already carries the host's config. Android 14's `NetworkSecurityConfigProvider.handleNewApplication` then throws "Found multiple conflicting per-domain rules" when the cleartext defaults differ (e.g. guest target SDK 28 vs host 35). `GuestRuntime` clears `applicationInfo.networkSecurityConfigRes` so the host policy stays authoritative; do not restore the guest resource.
- The engine is native-first: hidden-API exemption, libc storage isolation and `nativeLoad`
  redirection live in `reclone/src/main/cpp` (`libreclone.so`). Java cannot lift hidden-API policy
  (the runtime checks the caller's domain), so do not "simplify" `HiddenApi` back into a Java call.
- The lift runs as the first statement of `GuestRuntime.bootstrap`, from a normal JNI call. Never
  move it into `JNI_OnLoad`: that runs inside `System.loadLibrary` during `NativeCore`'s static
  initializer, and calling ART's `setHiddenApiExemptions` re-entrantly from there deadlocks — the
  guest logs "bootstrap requested" and then nothing, and the launch times out.
- The hidden-API lift tries the JNI path first and resolves the ART entry point only as a fallback;
  `HiddenApi.cpp` logs a breadcrumb before each step. A guest that dies right after "native log sink
  attached" was crashing in that first native call, and without breadcrumbs the Debug tab could not
  say where. `dladdr` must confirm a resolved symbol really lies in `libart.so` before it is called.
- Symbol resolution is Bcore's, not Dobby's: `findElfSymbol` uses the vendored SandHook `ElfImg`
  (`third_party/sandhook`) for `libart.so`, and `findSymbol` uses vendored `xdl` (`third_party/xdl`)
  for already-loaded libraries. Bcore ships no `xhook` — `xdl` is the same hexhacking family.
  Dobby is **only** the inline-hook backend: `DobbySymbolResolver` is banned because it returned an
  untrusted address and crashed the guest with `SEGV_MAPERR`. `libart.so` must never fall back to
  `dlopen`/`dlsym`: it sits in a non-public linker namespace, so those return null even though it
  is mapped. That mistake used to make the hidden-API lift and `nativeLoad` silently decline while
  `libc` hooks still worked.
- Dobby is vendored as prebuilt static libs for `arm64-v8a` and `armeabi-v7a` only. `abiFilters`
  and `third_party/dobby` must stay in sync (`tools/verify_static.sh` enforces it); adding an ABI
  requires a Dobby build for it.
- ReClone targets **only** `arm64-v8a` and `armeabi-v7a`, in both `:reclone` and `:app` (the app
  filter keeps dependency `.so` files for other ABIs out of the APK). The same list is exposed as
  `BuildConfig.SUPPORTED_ABIS`, and the installer intersects `Build.SUPPORTED_ABIS` with it so an
  x86 device is rejected at install time instead of failing with `UnsatisfiedLinkError` later.
  `tools/verify_static.sh` fails if the three lists disagree.
- `NativeCore.load()` must never throw: when the native core is unavailable the engine runs in a
  degraded, reported mode. Native capability must not become a hard launch requirement.
- `JNI_OnLoad` must never return `JNI_ERR`. ART answers that by rejecting the whole library
  (`UnsatisfiedLinkError: JNI_ERR returned from JNI_OnLoad in .../libreclone.so`), which silently
  takes the hidden-API exemption, the libc IO hooks and the `nativeLoad` redirect down together and
  names none of them. Natives are bound by
  `Java_io_reclone_engine_nativebridge_NativeCore_nativeRegisterNatives` (ART resolves the symbol
  against the calling class, so no `FindClass` and no class-loader guess), and `JNI_OnLoad` only has
  to accept the library. `tools/verify_static.sh` fails if it returns `JNI_ERR` again.
- Never report a native capability as "attempted and failed" without proof. `prepareHiddenApi()`
  used to return `HIDDEN_API_UNAVAILABLE` (2) when `!LOADED`, so the log read
  "hidden-API exemption status 2 (degraded)" even though nothing was attempted; the same silent
  `!LOADED` guard zeroed `installIoHooks`/`installNativeLoadHook`. It now returns
  `HIDDEN_API_SKIPPED` (3) and every skip logs `loadError()`. Keep the two cases distinct:
  2 = ART refused, 3 = never tried because the core is missing.
- Hidden-API exemption has two paths, ordered by API level: native (`cpp/HiddenApi.cpp`) below
  API 30, the `Unsafe` bypass (`hook/HiddenApiBypass.java`) first from API 30 — where both native
  halves are dead ends (JNI `GetMethodID` is filtered, libart ships stripped in the ART APEX).
  Enter through `hook/HiddenApi.prepare()` / `prepareCode()`, never `NativeCore.prepareHiddenApi()`
  directly, or the Unsafe path is skipped and the log says "all exemption paths failed" even
  though a working path existed.
- **Keep rules for engine classes belong in `reclone/consumer-rules.pro`, not
  `reclone/proguard-rules.pro`.** `:reclone`'s release build has `minifyEnabled false`, so its own
  file is dormant; only the consumer file reaches `:app`'s minified build.
  `HiddenApiBypass$Mirrors$*` must stay kept and unoptimised there: if R8 reorders those mirror
  fields the derived ART offsets point at the wrong slots, so the `Unsafe` writes corrupt the heap
  instead of failing cleanly. `check_hidden_api` fails when those rules go missing.
- `Reflector.findMethod` / `findMethodByCount` fall back to `HiddenApiBypass.getDeclaredMethods`
  when ordinary lookup finds nothing, so hooks still resolve hidden members on devices where every
  exemption path is refused.
- Guest proxy components are generated by `:virtual-components` from `virtualSlotCount`; never
  declare them in a hand-written manifest and never edit `build/generated/**`.
- `GuestProcessContract.EXTRA_SLOT_INDEX` must keep the value `io.reclone.engine.extra.SLOT_ID`:
  `GuestProcessService` reads that exact key, and a mismatch silently leaves guest processes
  unregistered.
- Engine UI (`LaunchActivity`, `PermissionActivity`) reaches host services through
  `EngineHostBridge` (`launches`, `permissions`, `guestForSession`) — do not import `ReCloneEngine`
  from an activity.
- `ActivityThread` hooking is Java-first, native-fallback: `HandlerCallbackHook` /
  `InstrumentationHook` try reflection, then `NativeActivityThreadFallback` repeats the field writes
  through JNI after the native hidden-API lift. Both paths must use `LaunchRewriter`; never fork the
  rewrite logic, or launches would differ depending on which path installed.
- The guest dex is opened with `GuestClassLoader`, **not** a plain `PathClassLoader`: guest classes
  must win over the host's. The parent has to be the host loader (the process runs the host app and
  engine code), so parent-first delegation answered an obfuscated guest class such as `V1.a` with
  the host APK's own class of that name — the visible symptom was
  `NoSuchMethodError: ... in class LV1/a; (declaration of 'V1.a' appears in .../io.reclone-.../base.apk)`.
  Framework and `io.reclone.*` stay parent-first on purpose (one copy of each engine type).
- A slot id is 0-based on both sides of the boundary: `registerGuest()` returning `0` is a success
  in `:guest0`, so never gate it with `> 0` (guard in `tools/verify_static.sh`,
  `check_launch_ids`). The guest used to treat it as "refused", unbind from the engine service it
  had just registered with and drop its host handle — the host then reported "The virtual process
  stopped unexpectedly" for a process that was alive.
- The JNI surface must survive minification: `reclone/consumer-rules.pro` keeps
  `nativebridge.NativeCore` (whole class) and `diagnostics.NativeLog`. The AGP default
  `-keepclasseswithmembernames` preserves native *names* but still lets R8 **remove** an unused
  native method, and `RegisterNatives` is all-or-nothing — one removed method turned the whole
  native core off in release builds. Registration is now per method and
  `nativeRegistrationError()` names the first method that failed.
- A guest process that dies must leave a trace: `LogcatPoller` always collects the `AndroidRuntime`
  and `libc` crash tags (`TagFilter` accepts them unconditionally). Before that, a crash produced no
  engine line at all and "The virtual process stopped unexpectedly" was undebuggable. Never install
  an uncaught-exception handler in the engine to fix this instead — see the rule above.
