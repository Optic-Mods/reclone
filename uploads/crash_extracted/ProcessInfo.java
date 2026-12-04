package io.virtualapp.crash;

import java.io.FileInputStream;

/**
 * Process identity, readable before the container exists.
 *
 * <p>Deliberately independent of any container/core singletons: this runs inside
 * {@code attachBaseContext}, where a failed startup is the very thing being reported, so nothing
 * here may depend on the container being up.
 */
final class ProcessInfo {

    /** Must match {@code android:process} on {@link CrashActivity} in the manifest. */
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
     * {@code Application.getProcessName()} is API 28+ and this module supports 21, so read the
     * kernel's view directly. This is the same source the framework itself uses.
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
