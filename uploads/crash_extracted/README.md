# Crash reporting subsystem

Recreated from `Optic-Mods/virtualApp-Revive` (`app/src/main/java/io/virtualapp/crash/`).

## How the design works

1. `CrashHandler.install(context)` is called once (from `Application.attachBaseContext`).
   It replaces the default uncaught-exception handler process-wide.
2. On any uncaught exception it builds an in-memory report via `CrashReport.build()`
   (time, stage, package/version, process/pid, thread, device, Android version, ABIs,
   full stack trace with causes and suppressed exceptions) and launches `CrashActivity`
   with the report as an intent extra. It sleeps 300 ms so the launch binder call lands,
   then kills its own process (`Process.killProcess` + `System.exit(10)`).
3. `CrashActivity` is declared with `android:process=":crash"` — a separate process with a
   healthy main looper, because the crashing process's looper is already dead. It uses only
   framework widgets and a framework theme so it can still inflate when the app's own
   theme/resources/libs are the cause of the crash. Buttons: Copy log, Share, Dismiss.
4. `ProcessInfo` reads `/proc/self/cmdline` (works below API 28) to detect the `:crash`
   process. In the crash-screen process the handler only logs to logcat, to avoid an
   infinite relaunch loop.
5. Nothing is persisted — the report is memory + intent extra only, so a crash is never
   replayed on a later launch.
6. `CrashHandler.setStage("...")` tags where the app was (`STAGE_STARTUP` vs
   `STAGE_RUNTIME`) so reports are distinguishable.

## Files

- `crash/CrashHandler.java` — handler install, stage tagging, report screen launch, self-kill
- `crash/CrashReport.java` — in-memory report formatter
- `crash/CrashActivity.java` — report screen (copy / share / dismiss), `:crash` process
- `crash/ProcessInfo.java` — `/proc/self/cmdline` process-name detection
- `crash/res/layout/activity_crash.xml` — framework-widget-only layout
- `crash/res/values/strings.xml` — screen strings
- `crash/manifest-snippet.xml` — the `:crash` activity declaration to merge

## Wiring

1. Copy `crash/*.java` to `app/src/main/java/io/virtualapp/crash/` (adjust the package if
   your application id differs), and `crash/res/**` into `app/src/main/res/`.
2. Merge `manifest-snippet.xml` into `AndroidManifest.xml`.
3. In `Application.attachBaseContext` (before anything that can throw):
   ```java
   CrashHandler.install(this);
   ```
4. After the container/startup succeeds, call `CrashHandler.setStage(CrashHandler.STAGE_RUNTIME);`
   — and anywhere else you want a finer-grained stage label.
5. In any code that runs in the `:crash` process, bail out early:
   ```java
   if (CrashHandler.isCrashScreen()) return;
   ```

## Verify

Add `throw new RuntimeException("test crash");` after `install()` in a debug build — the
`:crash` screen should appear with the full report, and Copy/Share/Dismiss should work.
