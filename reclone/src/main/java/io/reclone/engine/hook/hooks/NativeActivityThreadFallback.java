package io.reclone.engine.hook.hooks;

import android.app.Instrumentation;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.nativebridge.NativeCore;

/**
 * Installs the {@code ActivityThread} hooks through JNI. This is the primary path, not a fallback.
 *
 * <p>{@link HandlerCallbackHook} and {@link InstrumentationHook} perform the same installation with
 * Java reflection, which is subject to hidden-API policy: on a hardened device those field lookups
 * are refused, the launch is never rewritten, and the proxy activity runs instead of the guest, so
 * the app appears not to start. The native side lifts the exemption first and then writes the
 * fields with real JNI field ids — the same shape as the reference implementation.
 *
 * <p>Java keeps the part it is good at: supplying the {@link Handler.Callback} whose
 * {@code handleMessage} delegates to {@link LaunchRewriter}. Everything that can be refused
 * (resolving {@code ActivityThread}, reading {@code mH}, writing {@code mCallback} and
 * {@code mInstrumentation}) happens in {@code ActivityThreadFallback.cpp}.
 */
public final class NativeActivityThreadFallback {

    public static final String NAME = "native-activity-thread";

    private static final String TAG = "ReCloneHook";

    private static volatile int sInstallMask;
    private static volatile Handler.Callback sOriginalCallback;

    private NativeActivityThreadFallback() {
    }

    /** Both halves of the hook are in place. */
    public static boolean isInstalled() {
        return (sInstallMask & NativeCore.ACTIVITY_THREAD_COMPLETE)
                == NativeCore.ACTIVITY_THREAD_COMPLETE;
    }

    /** What the native installer managed to set (see the {@code ACTIVITY_THREAD_*} flags). */
    public static int installMask() {
        return sInstallMask;
    }

    /**
     * Installs the handler callback and the guest instrumentation through JNI.
     *
     * @param instrumentation guest {@code Instrumentation} to install; {@code null} installs only
     *                        the handler callback
     * @return bit mask of what was installed — {@link NativeCore#ACTIVITY_THREAD_CALLBACK},
     *         {@link NativeCore#ACTIVITY_THREAD_INSTRUMENTATION} — or {@code 0} when nothing was
     */
    public static int install(Instrumentation instrumentation) {
        int current = sInstallMask;
        if (current == NativeCore.ACTIVITY_THREAD_COMPLETE) {
            return current;
        }
        if (!NativeCore.isAvailable() || !NativeCore.isRegistered()) {
            // The Java hooks in GuestRuntime.installHooks() are the remaining route.
            return current;
        }
        try {
            Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
            Object activityThread = activityThreadClass == null ? null
                    : QuietReflector.callStatic(activityThreadClass, "currentActivityThread");
            if (activityThread == null) {
                Log.w(TAG, NAME + ": ActivityThread is not available yet");
                return current;
            }

            // Best effort: chain to a callback that was already installed. A refusal here is not
            // fatal (it only means the previous callback is skipped), and it has to happen before
            // the native side replaces the field.
            Handler.Callback original = currentCallback(activityThread);
            if (original != null) {
                sOriginalCallback = original;
            }

            int mask = NativeCore.installActivityThreadFallback(
                    activityThread, new LaunchCallback(), instrumentation);
            if (mask != 0) {
                sInstallMask = current | mask;
                Log.i(TAG, NAME + ": installed through JNI (mask " + sInstallMask + ")");
            } else {
                Log.w(TAG, NAME + ": native install failed; Java hook may still succeed");
            }
            return mask;
        } catch (Throwable error) {
            Log.w(TAG, NAME + ": install failed", error);
            return current;
        }
    }

    /** The callback that was on {@code mH} before us, or {@code null}. */
    private static Handler.Callback currentCallback(Object activityThread) {
        try {
            Object handler = QuietReflector.getField(activityThread, "mH");
            if (!(handler instanceof Handler)) {
                return null;
            }
            Object existing = QuietReflector.getField(handler, "mCallback");
            return existing instanceof Handler.Callback ? (Handler.Callback) existing : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /**
     * Runs on the main thread for every {@code ActivityThread.mH} message.
     *
     * Must stay trivial: it is on the launch path, and any exception here would take down the
     * guest's main thread.
     */
    private static final class LaunchCallback implements Handler.Callback {

        @Override
        public boolean handleMessage(Message message) {
            try {
                LaunchRewriter.rewrite(message);
            } catch (Throwable error) {
                Log.w(TAG, "launch rewrite failed", error);
            }
            Handler.Callback original = sOriginalCallback;
            return original != null && original.handleMessage(message);
        }
    }
}
