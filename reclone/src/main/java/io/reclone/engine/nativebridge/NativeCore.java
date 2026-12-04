package io.reclone.engine.nativebridge;

import android.util.Log;

/**
 * Java surface of {@code libreclone.so}.
 *
 * <p>The native core exists because three capabilities cannot be implemented in Java:
 *
 * <ul>
 *   <li>ART enforces hidden-API policy against the caller's domain, so
 *       {@code VMRuntime.setHiddenApiExemptions} is only effective when invoked from native code;
 *   <li>storage isolation has to intercept libc ({@code open}/{@code stat}/{@code access}/...),
 *       because java.io, SQLite, SharedPreferences and every NDK library end up there;
 *   <li>guest {@code .so} files only load when {@code Runtime.nativeLoad} is redirected.
 * </ul>
 *
 * <p>Nothing here ever throws: when the library is missing or a capability cannot be installed,
 * the engine keeps running in a degraded (Java-only) mode and reports that state honestly.
 */
public final class NativeCore {

    private static final String TAG = "ReCloneNativeCore";

    /** Exemption applied and read back from ART. */
    public static final int HIDDEN_API_OK = 0;
    /** Exemption call returned without error but could not be verified. */
    public static final int HIDDEN_API_PARTIAL = 1;
    /** No exemption path worked; hidden reflection must be considered unreliable. */
    public static final int HIDDEN_API_UNAVAILABLE = 2;

    /**
     * The lift was never attempted because the native core is not loaded. Distinct from
     * {@link #HIDDEN_API_UNAVAILABLE}, which means the exemption was attempted and refused.
     */
    public static final int HIDDEN_API_SKIPPED = 3;

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    private static volatile int sHiddenApiStatus = HIDDEN_API_UNAVAILABLE;
    private static volatile int sIoHookCount;
    private static volatile int sNativeLoadHooked;

    static {
        boolean loaded = false;
        String error = null;
        try {
            System.loadLibrary("reclone");
            loaded = true;
        } catch (Throwable throwable) {
            error = throwable.getClass().getSimpleName() + ": " + throwable.getMessage();
            Log.w(TAG, "libreclone.so unavailable, engine runs in Java-only mode", throwable);
        }
        LOADED = loaded;
        LOAD_ERROR = error;
    }

    private NativeCore() {
    }

    private static native boolean nativeInit();

    private static native int nativeDisableHiddenApi();

    private static native int nativeHiddenApiStatus();

    private static native void nativeAddIoRule(String from, String to);

    private static native void nativeAddIoWhitelist(String path);

    private static native void nativeClearIoRules();

    private static native int nativeIoRuleCount();

    private static native void nativeSetProcRedirects(String mapsPath, String cmdlinePath);

    private static native int nativeInstallIoHooks();

    private static native int nativeInstallNativeLoadHook(String guestLibDir);

    private static native int nativeInstalledHookCount();

    private static native int nativeInstallActivityThreadFallback(
            Object activityThread, Object handlerCallback, Object instrumentation);

    private static native String nativeVersion();

    /** True when the native core is present and callable. */
    public static boolean isAvailable() {
        return LOADED;
    }

    /** Human-readable reason why the native core is unavailable, or {@code null}. */
    public static String loadError() {
        return LOAD_ERROR;
    }

    public static String version() {
        if (!LOADED) {
            return "unavailable";
        }
        try {
            return nativeVersion();
        } catch (Throwable throwable) {
            Log.w(TAG, "version() failed", throwable);
            return "unavailable";
        }
    }

    /**
     * Lifts hidden-API restrictions for this process.
     *
     * @return one of {@link #HIDDEN_API_OK}, {@link #HIDDEN_API_PARTIAL},
     *         {@link #HIDDEN_API_UNAVAILABLE}
     */
    public static int prepareHiddenApi() {
        if (!LOADED) {
            // Reporting UNAVAILABLE here claimed the exemption had been attempted and refused. It
            // never ran: the native core is not loaded. Say so, with the real cause attached, so a
            // "degraded" log can never again be misread as "ART rejected the lift".
            Log.w(TAG, "hidden-API exemption not attempted: native core unavailable"
                    + (LOAD_ERROR.isEmpty() ? "" : " (" + LOAD_ERROR + ")"));
            sHiddenApiStatus = HIDDEN_API_SKIPPED;
            return sHiddenApiStatus;
        }
        try {
            sHiddenApiStatus = nativeDisableHiddenApi();
        } catch (Throwable throwable) {
            // The call could not run at all (for example the native method is not registered).
            // That is not the same as ART refusing the exemption, so do not report it as such.
            Log.w(TAG, "hidden-API exemption call failed to run", throwable);
            sHiddenApiStatus = HIDDEN_API_UNAVAILABLE;
        }
        return sHiddenApiStatus;
    }

    /** Last known hidden-API status without re-attempting the exemption. */
    public static int hiddenApiStatus() {
        return sHiddenApiStatus;
    }

    /** Registers a storage redirect: paths under {@code from} resolve to {@code to}. */
    public static void addIoRule(String from, String to) {
        if (!LOADED || from == null || to == null) {
            return;
        }
        try {
            nativeAddIoRule(from, to);
        } catch (Throwable throwable) {
            Log.w(TAG, "addIoRule failed for " + from, throwable);
        }
    }

    /** Marks a host-owned path as never redirectable. */
    public static void addIoWhitelist(String path) {
        if (!LOADED || path == null) {
            return;
        }
        try {
            nativeAddIoWhitelist(path);
        } catch (Throwable throwable) {
            Log.w(TAG, "addIoWhitelist failed for " + path, throwable);
        }
    }

    public static void clearIoRules() {
        if (!LOADED) {
            return;
        }
        try {
            nativeClearIoRules();
        } catch (Throwable throwable) {
            Log.w(TAG, "clearIoRules failed", throwable);
        }
    }

    public static int ioRuleCount() {
        if (!LOADED) {
            return 0;
        }
        try {
            return nativeIoRuleCount();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /** Points /proc/self/maps and /proc/self/cmdline at sanitised copies. */
    public static void setProcRedirects(String mapsPath, String cmdlinePath) {
        if (!LOADED) {
            return;
        }
        try {
            nativeSetProcRedirects(mapsPath, cmdlinePath);
        } catch (Throwable throwable) {
            Log.w(TAG, "setProcRedirects failed", throwable);
        }
    }

    /** @return the number of libc functions hooked; 0 means no storage isolation. */
    public static int installIoHooks() {
        if (!LOADED) {
            // Silence here is why "storage isolation unavailable" had no explanation attached.
            Log.w(TAG, "installIoHooks skipped: native core unavailable"
                    + (LOAD_ERROR.isEmpty() ? "" : " (" + LOAD_ERROR + ")"));
            return 0;
        }
        try {
            sIoHookCount = nativeInstallIoHooks();
        } catch (Throwable throwable) {
            Log.w(TAG, "installIoHooks failed", throwable);
            sIoHookCount = 0;
        }
        return sIoHookCount;
    }

    public static int ioHookCount() {
        return sIoHookCount;
    }

    /** @return 1 when {@code Runtime.nativeLoad} was redirected, 0 otherwise. */
    public static int installNativeLoadHook(String guestLibDir) {
        if (!LOADED || guestLibDir == null) {
            Log.w(TAG, "installNativeLoadHook skipped: "
                    + (!LOADED ? "native core unavailable"
                    + (LOAD_ERROR.isEmpty() ? "" : " (" + LOAD_ERROR + ")") : "no guest lib dir"));
            return 0;
        }
        try {
            sNativeLoadHooked = nativeInstallNativeLoadHook(guestLibDir);
        } catch (Throwable throwable) {
            Log.w(TAG, "installNativeLoadHook failed", throwable);
            sNativeLoadHooked = 0;
        }
        return sNativeLoadHooked;
    }

    public static boolean isNativeLoadHooked() {
        return sNativeLoadHooked == 1;
    }

    public static int installedHookCount() {
        if (!LOADED) {
            return 0;
        }
        try {
            return nativeInstalledHookCount();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * Installs the {@code ActivityThread} hooks through JNI instead of Java reflection.
     *
     * <p>Used when the Java path cannot reach {@code mH} or {@code mInstrumentation}, which happens
     * on devices that refuse the reflective lookup. The native side lifts the hidden-API
     * restriction before touching the fields, so this succeeds exactly where the Java path fails.
     *
     * @param activityThread  the object from {@code ActivityThread.currentActivityThread()}
     * @param handlerCallback a {@code Handler.Callback} rewriting proxy launches, or {@code null}
     * @param instrumentation the guest {@code Instrumentation} to install, or {@code null}
     * @return bit mask: 1 = handler callback installed, 2 = instrumentation installed, 0 = failed
     */
    public static int installActivityThreadFallback(Object activityThread,
                                                    Object handlerCallback,
                                                    Object instrumentation) {
        if (!LOADED || activityThread == null) {
            return 0;
        }
        try {
            return nativeInstallActivityThreadFallback(activityThread, handlerCallback,
                    instrumentation);
        } catch (Throwable throwable) {
            Log.w(TAG, "installActivityThreadFallback failed", throwable);
            return 0;
        }
    }
}
