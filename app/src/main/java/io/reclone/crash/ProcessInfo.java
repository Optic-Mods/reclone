package io.reclone.crash;

import java.io.FileInputStream;

/**
 * Process identity that works before the virtual engine exists.
 *
 * <p>Deliberately independent of engine singletons: this runs inside
 * {@code attachBaseContext}, where a failed startup is exactly what is being
 * reported, so nothing here may depend on the engine being up.
 */
final class ProcessInfo {

    /** Must match {@code android:process} on CrashActivity in the manifest. */
    private static final String CRASH_SCREEN_SUFFIX = ":crash";

    private static volatile String sName;

    private ProcessInfo() {
    }

    static String name() {
        String cached = sName;
        if (cached != null) {
            return cached;
        }
        synchronized (ProcessInfo.class) {
            if (sName == null) {
                sName = readCmdline();
            }
            return sName;
        }
    }

    static boolean isCrashScreen() {
        return name().endsWith(CRASH_SCREEN_SUFFIX);
    }

    /**
     * {@code Application.getProcessName()} is API 28+; reading the kernel's view
     * directly also covers older processes and needs no framework call.
     */
    private static String readCmdline() {
        try {
            FileInputStream in = new FileInputStream("/proc/self/cmdline");
            try {
                byte[] buffer = new byte[128];
                int read = in.read(buffer);
                if (read > 0) {
                    int end = 0;
                    while (end < read && buffer[end] != 0) {
                        end++;
                    }
                    if (end > 0) {
                        return new String(buffer, 0, end, "UTF-8");
                    }
                }
            } finally {
                in.close();
            }
        } catch (Throwable ignored) {
            // Falls through to the placeholder below.
        }
        return "unknown";
    }
}
