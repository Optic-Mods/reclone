package io.virtualapp.crash;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Formats the crash text that the screen shows and the clipboard receives.
 *
 * <p>Holds no state and touches no storage: the report is built in memory and handed straight to
 * {@link CrashActivity} through its intent, so a crash is never replayed on a later launch.
 */
final class CrashReport {

    private CrashReport() {
    }

    /**
     * @param stage where the app was when it died, so a startup failure is distinguishable from a
     *              runtime one
     */
    static String build(Context context, Throwable error, String stage) {
        StringBuilder out = new StringBuilder(4096);
        out.append("App crash report\n");
        out.append("========================\n");
        out.append("time    : ").append(timestamp()).append('\n');
        out.append("stage   : ").append(stage).append('\n');
        out.append("package : ").append(context.getPackageName()).append('\n');
        appendVersion(context, out);
        out.append("process : ").append(ProcessInfo.name())
                .append(" (pid ").append(Process.myPid()).append(")\n");

        Thread thread = Thread.currentThread();
        out.append("thread  : ").append(thread.getName())
                .append(" (id ").append(thread.getId()).append(")\n");
        out.append('\n');

        out.append("device  : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        out.append("android : ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        out.append("build   : ").append(Build.ID).append('\n');
        out.append("abis    : ").append(join(Build.SUPPORTED_ABIS)).append('\n');
        out.append('\n');

        out.append("stack trace\n");
        out.append("-----------\n");
        StringWriter buffer = new StringWriter();
        PrintWriter writer = new PrintWriter(buffer);
        // Renders the cause chain and suppressed exceptions for us.
        error.printStackTrace(writer);
        writer.flush();
        out.append(buffer);
        out.append('\n');
        return out.toString();
    }

    private static void appendVersion(Context context, StringBuilder out) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            out.append("version : ").append(info.versionName)
                    .append(" (").append(info.versionCode).append(")\n");
        } catch (Throwable ignored) {
            out.append("version : unknown\n");
        }
    }

    private static String join(String[] values) {
        if (values == null || values.length == 0) {
            return "unknown";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.append(", ");
            }
            out.append(values[i]);
        }
        return out.toString();
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(new Date());
    }
}
