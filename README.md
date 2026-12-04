# ReClone

[![Android CI](https://github.com/Optic-Mods/ReClone/actions/workflows/android.yml/badge.svg)](https://github.com/Optic-Mods/ReClone/actions/workflows/android.yml)

ReClone is a modular Android project for building an app-virtualization platform. It now has real multi-process startup and AIDL/Binder IPC: the host engine runs in the main process, guest services run in `:guest0`–`:guest3`, and a dedicated `:crash` process reports startup failures. Framework hooking, proxy components and native shims are still out of scope.

## Modules

| Module | Type | Responsibility |
| --- | --- | --- |
| `:app` | Android application | UI, navigation, host app picker, settings, crash reporting. Depends only on the public engine API. |
| `:reclone` | Android library | Engine facade, app registry, AIDL contracts, Binder registry, guest process services, process allocator, compatibility layer. |

The library's Gradle module is named `:reclone`; its Kotlin packages remain under `io.reclone.engine` because that package describes the engine API, not the Gradle module.

### Application → engine boundary

`io.reclone.engine.api.VirtualEngine` is the only contract used by `:app`. `AppRepository` wraps it, and `AppViewModel` exposes observable state to fragments. The UI never calls framework hooks, reflection, Binder internals, or native code. The crash handler is the one exception: it is framework-only and lives in `io.reclone.crash`.

Key API types: `VirtualAppInfo`, `InstallSource`, `InstallResult`, `LaunchResult`, `EngineInfo`, `EngineConfiguration`, and `VirtualEngineCallback`.

## Crash reporting

`CrashHandler.install()` runs in `Application.attachBaseContext()`, before `ReClone.initialize()`, so failures during engine startup are captured. On an uncaught exception it builds an in-memory `CrashReport` and launches `CrashActivity` in `:crash` — a separate process with a healthy main looper — then exits the failed process. The report screen uses only framework widgets and a framework theme, so it can render even when ReClone's own resources caused the crash. Copy, Share and Dismiss are available. Reports are never persisted or replayed.

The crash process skips engine initialization to avoid an infinite relaunch loop. After a successful engine boot the handler's stage changes from `Application startup` to `Runtime`.

## Process and Binder architecture

- `IVirtualEngineService.aidl` is the host registry; guest processes attach to it with `IGuestProcess` and `IGuestCallback` handles.
- `EngineBinderRegistry` tracks live guests, validates the per-slot token, links binder death recipients and notifies observers.
- `BinderEngineTransport` is the local facade used by `ReCloneEngine`; guest processes use real Binder transactions to reach the same service.
- `BinderProcessAllocator` reserves a free slot, starts one of four manifest-declared guest services, and releases the slot when the guest stops or its binder dies.
- `GuestFramework`/`VirtualFramework` own guest-side identity and lifecycle callbacks.

**What is real:** OS process creation, Binder IPC, registration, token validation, binder-death cleanup, and lifecycle callbacks.
**What is not implemented:** AMS/PMS hooking, proxy components, file/storage redirection and native shims. Guest processes do not yet run cloned app code in isolation.

## Android compatibility

- `minSdk 28`; `compileSdk`/`targetSdk 35`.
- All `Build.VERSION.SDK_INT` checks live in `io.reclone.engine.compat.AndroidCompat` and `CompatPolicy`. New Android versions can be added by extending the policy without changing the UI or the facade.
- Engine components are declared in `reclone/src/main/AndroidManifest.xml` and are not exported.

## Tests and CI

`.github/workflows/android.yml` runs three independent jobs on every push and pull request to `main`:

- **JVM unit tests** — `./gradlew testDebugUnitTest`, with reports uploaded as artifacts.
- **Debug APK** — `./gradlew :app:assembleDebug`, signature verified with `apksigner`, APK uploaded as an artifact.
- **Signed release APK** — `./gradlew :app:assembleRelease`, signature verified with `apksigner`, APK uploaded as an artifact.

All jobs use JDK 17, an explicitly installed Android SDK, and Gradle build caching. Unit tests cover slot allocation/release, launch validation, compatibility capabilities and the AIDL data holder without needing a device.

## Reference implementation

NewBlackbox is vendored under `reference/NewBlackbox/` and excluded by `.gitignore`. It is a learning reference only: no code from it is compiled into ReClone. Its app grid, add-app picker and settings toggles informed the UI structure.

## Building

1. Open the repository root in Android Studio (or point `ANDROID_HOME` at an installed SDK).
2. Let Gradle sync; the wrapper uses Gradle 8.9 with AGP 8.7.3 and Kotlin 1.9.24.
3. Run `:app` on a device or emulator with Android 9 (API 28) or newer.

No Android SDK is installed or configured by this repository. `local.properties` is ignored and must be generated by your IDE.

## Signing

Both `debug` and `release` are signed with the same upload key, so every variant installs over the others without signature mismatches.

- `signing.properties` holds `storeFile`, `storePassword`, `keyAlias` and `keyPassword`; `keystore_fa96dae7.jks` is the keystore they point at.
- `app/build.gradle` loads the file at configuration time and shares a single `upload` signing config between both build types.
- If `signing.properties` or the keystore is missing, the build still configures: debug falls back to the default debug keystore and release comes out unsigned.

> The keystore and its passwords are committed to this public repository. Anyone can therefore build APKs signed with this key. Treat it as a development/CI key only and replace it with a private key before publishing to any store.

## Current limitations

- Framework hooking and native isolation are not implemented; guest processes do not run cloned app code yet.
- Installed app metadata persists locally, but APK files are not copied or verified yet.
- Four guest process slots are supported; exceeding them fails the launch explicitly.
