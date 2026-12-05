package io.reclone.engine.nativebridge;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.diagnostics.NativeLog;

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
 *
 * <p>Two independent steps decide whether the core is callable, and they fail for different
 * reasons, so they are tracked separately:
 *
 * <ol>
 *   <li><b>load</b> — {@code System.loadLibrary} accepted the {@code .so}. ART rejects it if
 *       {@code JNI_OnLoad} returns {@code JNI_ERR}; the exception then names only the library,
 *       which is why {@code JNI_OnLoad} must always succeed (see {@code JniBridge.cpp}).
 *   <li><b>registration</b> — the JNI table was bound by {@code nativeRegisterNatives}. Without
 *       it every {@code native*} call throws {@code UnsatisfiedLinkError}, so it is reported here
 *       rather than surfacing later as a mystery failure inside a capability call.
 * </ol>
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
     * The lift was never attempted because the native core is not callable. Distinct from
     * {@link #HIDDEN_API_UNAVAILABLE}, which means the exemption was attempted and refused.
     */
    public static final int HIDDEN_API_SKIPPED = 3;

    /** Bit flag: the {@code ActivityThread.mH} callback was installed through JNI. */
    public static final int ACTIVITY_THREAD_CALLBACK = 1;
    /** Bit flag: the guest {@code Instrumentation} was installed through JNI. */
    public static final int ACTIVITY_THREAD_INSTRUMENTATION = 2;
    /** Both {@code ActivityThread} halves installed. */
    public static final int ACTIVITY_THREAD_COMPLETE =
            ACTIVITY_THREAD_CALLBACK | ACTIVITY_THREAD_INSTRUMENTATION;

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    /** True when the JNI table is bound; without it every {@code native*} call throws. */
    private static final boolean REGISTERED;
    private static final String REGISTER_ERROR;

    private static volatile int sHiddenApiStatus = HIDDEN_API_UNAVAILABLE;
    private static volatile int sIoHookCount;
    private static volatile int sNativeLoadHooked;
    private static volatile boolean sLogSinkAttached;

    static {
        boolean loaded = false;
        String error = null;
        try {
            System.loadLibrary("reclone");
            loaded = true;
        } catch (Throwable throwable) {
            error = describe(throwable);
            Log.w(TAG, "libreclone.so unavailable, engine runs in Java-only mode", throwable);
        }
        LOADED = loaded;
        LOAD_ERROR = error;

        boolean registered = false;
        String registerError = null;
        if (loaded) {
            try {
                int failed = nativeRegisterNatives();
                registered = failed == 0;
                if (!registered) {
                    registerError = describeRegistration(failed);
                }
            } catch (Throwable throwable) {
                // The symbol is missing from the library, so registration cannot even be attempted.
                registerError = describe(throwable);
            }
            if (!registered) {
                Log.w(TAG, "native methods not registered, engine runs in Java-only mode: "
                        + registerError);
            }
        }
        REGISTERED = registered;
        REGISTER_ERROR = registerError;

        if (registered) {
            // Bind the native→Java log sink before anything native runs. From here on every
            // LOGI/LOGW/LOGE in libreclone.so lands in the Debug tab (and logcat), which is the
            // only way a native failure such as a refused hidden-API field write is visible
            // without adb attached.
            try {
                nativeAttachLogSink(NativeLog.class);
                sLogSinkAttached = nativeLogSinkAttached();
            } catch (Throwable throwable) {
                Log.w(TAG, "native log sink could not be attached", throwable);
            }
        }
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        return throwable.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /**
     * Names what the JNI registration lost.
     *
     * <p>{@link #nativeRegisterNatives} now binds one method at a time and returns how many failed,
     * so a degraded engine can say which capability is missing. The previous all-or-nothing table
     * reported the same opaque sentence for every cause, and the real one — a single native method
     * that the release build shrank away, taking the hidden-API exemption, the libc IO hooks and the
     * native activity-thread hooks with it — was invisible in the log.
     */
    private static String describeRegistration(int failed) {
        String name = null;
        if (failed > 0) {
            try {
                name = nativeRegistrationError();
            } catch (Throwable ignored) {
                // The helper is missing too: report the count alone.
            }
        }
        StringBuilder message = new StringBuilder();
        if (failed < 0) {
            message.append("registration was refused");
        } else {
            message.append(failed).append(" native method(s) could not be bound");
        }
        if (name != null && !name.isEmpty()) {
            message.append(", first: ").append(name);
        }
        return message.toString();
    }

    private NativeCore() {
    }

    /**
     * Binds the JNI table. Called from the static initializer; returns {@code JNI_OK} (0) on
     * success. Bound by its conventional symbol name, so this works even when the class cannot be
     * found from {@code JNI_OnLoad}.
     */
    private static native int nativeRegisterNatives();

    /**
     * Name of the first native method the last registration could not bind, or {@code null}.
     *
     * <p>Bound by its conventional symbol name, exactly like {@link #nativeRegisterNatives}, so it
     * stays callable even when the method table above it could not be bound at all.
     */
    private static native String nativeRegistrationError();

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

    private static native void nativeAttachLogSink(Class<?> sinkClass);

    private static native boolean nativeLogSinkAttached();

    private static native String nativeVersion();

    /** True when the library loaded. Registration is reported separately by {@link #isRegistered}. */
    public static boolean isAvailable() {
        return LOADED;
    }

    /** True when the native methods are bound and callable. */
    public static boolean isRegistered() {
        return REGISTERED;
    }

    /** Human-readable reason why the native core could not be loaded, or {@code null}. */
    public static String loadError() {
        return LOAD_ERROR;
    }

    /** Human-readable reason why the native methods could not be bound, or {@code null}. */
    public static String registrationError() {
        return REGISTER_ERROR;
    }

    /**
     * One line explaining why the native core is not callable, or {@code null} when it is. This is
     * what a degraded-mode log should print: it distinguishes "the .so never loaded" from "the .so
     * loaded but bound nothing".
     */
    public static String unavailableReason() {
        if (!LOADED) {
            return LOAD_ERROR == null ? "libreclone.so did not load" : LOAD_ERROR;
        }
        if (!REGISTERED) {
            return REGISTER_ERROR == null ? "native methods are not bound" : REGISTER_ERROR;
        }
        return null;
    }

    /** Both steps succeeded, so every {@code native*} call can be made. */
    private static boolean usable() {
        return LOADED && REGISTERED;
    }

    public static String version() {
        if (!usable()) {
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
        if (!usable()) {
            // Reporting UNAVAILABLE here claimed the exemption had been attempted and refused. It
            // never ran: the native core is not callable. Say so, with the real cause attached, so
            // a "degraded" log can never again be misread as "ART rejected the lift".
            Log.w(TAG, "hidden-API exemption not attempted: " + unavailableReason());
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
        if (!usable() || from == null || to == null) {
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
        if (!usable() || path == null) {
            return;
        }
        try {
            nativeAddIoWhitelist(path);
        } catch (Throwable throwable) {
            Log.w(TAG, "addIoWhitelist failed for " + path, throwable);
        }
    }

    public static void clearIoRules() {
        if (!usable()) {
            return;
        }
        try {
            nativeClearIoRules();
        } catch (Throwable throwable) {
            Log.w(TAG, "clearIoRules failed", throwable);
        }
    }

    public static int ioRuleCount() {
        if (!usable()) {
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
        if (!usable()) {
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
        if (!usable()) {
            // Silence here is why "storage isolation unavailable" had no explanation attached.
            Log.w(TAG, "installIoHooks skipped: " + unavailableReason());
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
        if (guestLibDir == null) {
            Log.w(TAG, "installNativeLoadHook skipped: no guest lib dir");
            return 0;
        }
        if (!usable()) {
            Log.w(TAG, "installNativeLoadHook skipped: " + unavailableReason());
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

    /** True when native {@code LOG*} output reaches the in-memory debug stream. */
    public static boolean isLogSinkAttached() {
        return sLogSinkAttached;
    }

    public static int installedHookCount() {
        if (!usable()) {
            return 0;
        }
        try {
            return nativeInstalledHookCount();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * Installs the {@code ActivityThread} hooks through JNI. This is the primary path.
     *
     * <p>The native side lifts the hidden-API restriction and then writes {@code mH.mCallback} and
     * {@code mInstrumentation} with real JNI field ids, so it succeeds where reflection is refused.
     * {@link io.reclone.engine.hook.hooks.HandlerCallbackHook} and
     * {@link io.reclone.engine.hook.hooks.InstrumentationHook} remain the fallback for builds whose
     * native core is unavailable.
     *
     * @param activityThread  the object from {@code ActivityThread.currentActivityThread()}
     * @param handlerCallback a {@code Handler.Callback} rewriting proxy launches, or {@code null}
     * @param instrumentation the guest {@code Instrumentation} to install, or {@code null}
     * @return bit mask: 1 = handler callback installed, 2 = instrumentation installed, 0 = failed
     */
    public static int installActivityThreadFallback(Object activityThread,
                                                    Object handlerCallback,
                                                    Object instrumentation) {
        if (!usable() || activityThread == null) {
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
