package io.reclone.engine.hook.hooks;

import android.app.Instrumentation;
import android.util.Log;

import io.reclone.engine.hook.IHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestInstrumentation;

/**
 * Installs {@link GuestInstrumentation} into the running {@code ActivityThread}.
 *
 * <p>A freshly constructed {@code Instrumentation} has no thread or context, and almost every
 * method it offers depends on those, so the state of the original instance is copied across before
 * the swap. If the swap fails the process keeps the stock instrumentation: guest activities then
 * still launch, they simply do not get guest resources.
 */
public final class InstrumentationHook implements IHook {

    public static final String NAME = "instrumentation";

    private static final String TAG = "ReCloneHook";

    private Object mActivityThread;
    private Instrumentation mOriginal;
    private GuestInstrumentation mGuestInstrumentation;
    private volatile boolean mInstalled;

    /**
     * The guest instrumentation instance, whether or not the Java swap succeeded.
     *
     * <p>Exposed so {@link NativeActivityThreadFallback} can install the very same instance when
     * the reflective field write is refused.
     */
    public Instrumentation guestInstrumentation() {
        return mGuestInstrumentation;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int minimumApiLevel() {
        return 28;
    }

    @Override
    public boolean isInstalled() {
        return mInstalled;
    }

    @Override
    public boolean install() {
        if (mInstalled) {
            return true;
        }
        try {
            Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
            if (activityThreadClass == null) {
                return false;
            }
            Object activityThread = QuietReflector.callStatic(activityThreadClass,
                    "currentActivityThread");
            if (activityThread == null) {
                Log.w(TAG, NAME + ": no ActivityThread yet");
                return false;
            }
            Object current = QuietReflector.getField(activityThread, "mInstrumentation");
            if (!(current instanceof Instrumentation)) {
                Log.w(TAG, NAME + ": mInstrumentation is not an Instrumentation");
                return false;
            }
            if (current instanceof GuestInstrumentation) {
                mGuestInstrumentation = (GuestInstrumentation) current;
                mInstalled = true;
                return true;
            }

            GuestInstrumentation replacement = new GuestInstrumentation();
            copyState((Instrumentation) current, replacement);
            mGuestInstrumentation = replacement;

            if (!QuietReflector.setField(activityThread, "mInstrumentation", replacement)) {
                Log.w(TAG, NAME + ": cannot replace mInstrumentation");
                return false;
            }

            mActivityThread = activityThread;
            mOriginal = (Instrumentation) current;
            mInstalled = true;
            Log.i(TAG, NAME + ": installed");
            return true;
        } catch (Throwable error) {
            Log.w(TAG, NAME + ": install failed", error);
            return false;
        }
    }

    @Override
    public void uninstall() {
        if (mActivityThread != null && mOriginal != null) {
            QuietReflector.setField(mActivityThread, "mInstrumentation", mOriginal);
        }
        mInstalled = false;
    }

    private void copyState(Instrumentation from, Instrumentation to) {
        String[] fields = {"mThread", "mAppContext", "mInstrContext", "mComponent", "mProfiler"};
        for (String field : fields) {
            Object value = QuietReflector.getField(from, field);
            if (value != null) {
                QuietReflector.setField(to, field, value);
            }
        }
    }
}
