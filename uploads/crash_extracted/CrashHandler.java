package io.virtualapp.crash;

import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.util.Log;

/**
 * Installs a default uncaught-exception handler that formats the crash and hands it to
 * {@link CrashActivity} in a separate process.
 *
 * <p>Nothing is persisted. The report is built in memory and travels to the screen as an intent
 * extra, which is also why a crash can never be shown twice.
 *
 * <p>{@link CrashActivity} runs in its own {@code :crash} process on purpose. A crash during
 * {@code attachBaseContext} happens on the main thread, inside
 * {@code ActivityThread.handleBindApplication}: the exception unwinds out of {@code Looper.loop()},
 * so the main looper is already dead when this handler runs. An activity in that process would be
 * scheduled onto a dead looper and never created — only a separate process, with its own healthy
 * main thread, can render the report.
 */
public final class CrashHandler {

    private static final String TAG = "CrashHandler";

    /** Container not up yet: the interesting case, because startup throws on failure. */
    public static final String STAGE_STARTUP = "Application startup";
    /** Container running. */
    public static final String STAGE_RUNTIME = "Runtime";

    /** Lets the launch request reach the system before this process is killed. */
    private static final long LAUNCH_GRACE_MS = 300L;

    private static volatile boolean sInstalled;
    private static volatile String sStage = STAGE_STARTUP;

    private CrashHandler() {
    }

    /** Narrows down where a later crash came from. Cheap; safe to call often. */
    public static void setStage(String stage) {
        sStage = stage;
    }

    /**
     * True in the process that only renders reports. Callers must not start the container there.
     */
    public static boolean isCrashScreen() {
        return ProcessInfo.isCrashScreen();
    }

    public static void install(Context context) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;

        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final boolean crashScreen = ProcessInfo.isCrashScreen();

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                String stage = sStage;
                try {
                    if (crashScreen) {
                        // The report screen itself died. Relaunching it would loop forever, so
                        // this crash only goes to logcat.
                        Log.e(TAG, "crash screen failed while rendering a " + stage + " report", error);
                    } else {
                        String report = CrashReport.build(app, error, stage);
                        show(app, report);
                        Log.e(TAG, "captured a " + stage + " crash", error);
                    }
                } catch (Throwable ignored) {
                    // A handler that throws while handling a crash is worse than a lost report.
                }
                // The default handler is deliberately not delegated to: it would put the system
                // "keeps stopping" dialog on top of the screen the user is about to read.
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
    }

    private static void show(Context context, String report) {
        Intent intent = new Intent(context, CrashActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        intent.putExtra(CrashActivity.EXTRA_REPORT, report);
        context.startActivity(intent);
        // The binder call above has already reached the system when it returns; the grace period
        // only covers the handover, because this process is killed on the next line.
        try {
            Thread.sleep(LAUNCH_GRACE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
