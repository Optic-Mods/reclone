package io.reclone.engine.diagnostics;

/**
 * Native-to-Java log sink for {@code libreclone.so}.
 *
 * <p>{@code Log.h} on the C++ side calls this for every {@code LOGI}/{@code LOGW}/{@code LOGE}, so
 * native hook failures (hidden-API refusals, libc hook trampolines, {@code ActivityThread} field
 * writes) appear in the Debug tab next to the Java and guest lines instead of only in logcat.
 *
 * <p>Constraints this method must respect, because it is called from arbitrary native threads:
 *
 * <ul>
 *   <li>it must not throw — an exception would unwind into C++ with no handler there;
 *   <li>it must be cheap — the native side may call it from hook trampolines;
 *   <li>it must never call back into native code, or the sink would recurse (the native side also
 *       guards against that, but both ends should stay safe).
 * </ul>
 */
public final class NativeLog {

    /** Native timestamps are not carried across; the sink stamps on arrival. */
    private static final String TAG = "ReCloneNative";

    private NativeLog() {
    }

    /**
     * Entry point referenced by the native sink. Kept public and static with this exact signature:
     * {@code NativeLog.cpp} resolves it by name and descriptor {@code (ILjava/lang/String;Ljava/lang/String;)V}.
     *
     * @param priority {@code android.util.Log} priority (2..6)
     * @param tag      native tag, usually {@code ReCloneNative}
     * @param message  formatted message, already fully rendered by {@code vsnprintf}
     */
    public static void onNativeLog(int priority, String tag, String message) {
        try {
            // Route through Log, not android.util.Log: Log adds the process label and feeds the
            // store. It also mirrors to logcat, so the line is not lost when no UI is attached.
            Log.println(priority, tag == null || tag.isEmpty() ? TAG : tag, message);
        } catch (Throwable ignored) {
            // A logging failure must never escape into native code.
        }
    }
}
