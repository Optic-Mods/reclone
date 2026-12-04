package io.reclone.engine.hook.hooks;

import android.app.Instrumentation;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.nativebridge.NativeCore;

/**
 * Native fallback for the {@code ActivityThread} hooks.
 *
 * <p>{@link HandlerCallbackHook} and {@link InstrumentationHook} install themselves through Java
 * reflection. On devices that refuse those lookups the launch would never be rewritten, the proxy
 * activity would run instead of the guest, and the app would appear to "not start". This class
 * retries the same installation through JNI, which succeeds because the native side lifts the
 * hidden-API restriction first.
 *
 * <p>Order is deliberate: Java first (cheaper, debuggable, no JNI dependency), native only for the
 * parts that failed.
 */
public final class NativeActivityThreadFallback {

    public static final String NAME = "native-activity-thread";

    private static final String TAG = "ReCloneHook";

    private static volatile boolean sInstalled;
    private static volatile int sInstallMask;
    private static volatile Handler.Callback sOriginalCallback;

    private NativeActivityThreadFallback() {
    }

    public static boolean isInstalled() {
        return sInstalled;
    }

    /** @return bit mask of what the native installer managed to set (0 when it failed). */
    public static int installMask() {
        return sInstallMask;
    }

    /**
     * Installs whatever the Java path could not.
     *
     * @param javaHandlerHookInstalled   true when {@link HandlerCallbackHook} already works
     * @param javaInstrumentationInstalled true when {@link InstrumentationHook} already works
     * @param instrumentation            the guest instrumentation to install when needed
     */
    public static boolean install(boolean javaHandlerHookInstalled,
                                 boolean javaInstrumentationInstalled,
                                 Instrumentation instrumentation) {
        if (sInstalled || !NativeCore.isAvailable()) {
            return sInstalled;
        }
        if (javaHandlerHookInstalled && javaInstrumentationInstalled) {
            return true;
        }
        try {
            Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
            Object activityThread = activityThreadClass == null ? null
                    : QuietReflector.callStatic(activityThreadClass, "currentActivityThread");
            if (activityThread == null) {
                Log.w(TAG, NAME + ": ActivityThread unavailable, cannot fall back");
                return false;
            }

            Handler.Callback callback = null;
            if (!javaHandlerHookInstalled) {
                Object handler = QuietReflector.getField(activityThread, "mH");
                if (handler instanceof Handler) {
                    Object existing = QuietReflector.getField(handler, "mCallback");
                    sOriginalCallback = existing instanceof Handler.Callback
                            ? (Handler.Callback) existing
                            : null;
                }
                callback = new FallbackCallback();
            }

            Instrumentation guestInstrumentation =
                    javaInstrumentationInstalled ? null : instrumentation;
            if (callback == null && guestInstrumentation == null) {
                return false;
            }

            int mask = NativeCore.installActivityThreadFallback(activityThread, callback,
                    guestInstrumentation);
            sInstallMask = mask;
            sInstalled = mask != 0;
            if (!sInstalled) {
                Log.w(TAG, NAME + ": native install failed too; launches will not be rewritten");
            } else {
                Log.i(TAG, NAME + ": installed through JNI (mask " + mask + ")");
            }
            return sInstalled;
        } catch (Throwable error) {
            Log.w(TAG, NAME + ": fallback failed", error);
            return false;
        }
    }

    private static final class FallbackCallback implements Handler.Callback {

        @Override
        public boolean handleMessage(Message message) {
            LaunchRewriter.rewrite(message);
            Handler.Callback original = sOriginalCallback;
            return original != null && original.handleMessage(message);
        }
    }
}
