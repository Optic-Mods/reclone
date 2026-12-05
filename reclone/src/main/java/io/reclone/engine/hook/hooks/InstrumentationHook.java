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
 *
 * <p>Construction is split out as {@link #prepare()} because the instance is also installed by
 * {@link NativeActivityThreadFallback}, which writes {@code mInstrumentation} through JNI. Both
 * paths must put the *same* instance in place — building it twice would leave the guest with an
 * instrumentation that never received the original's state.
 */
public final class InstrumentationHook implements IHook {

    public static final String NAME = "instrumentation";

    private static final String TAG = "ReCloneHook";

    private Object mActivityThread;
    private Instrumentation mOriginal;
    private Instrumentation mGuestInstrumentation;
    private volatile boolean mInstalled;

    /**
     * The guest instrumentation instance, whether or not any swap has happened yet.
     *
     * <p>Exposed so {@link NativeActivityThreadFallback} can install the very same instance when
     * the reflective field write is refused. Call {@link #prepare()} first.
     */
    public Instrumentation guestInstrumentation() {
        return mGuestInstrumentation;
    }

    /**
     * Builds the guest instrumentation and copies the original's state across, without writing the
     * {@code ActivityThread} field.
     *
     * @return the instance to install, or {@code null} when the original could not be read
     */
    public Instrumentation prepare() {
        if (mGuestInstrumentation != null) {
            return mGuestInstrumentation;
        }
        try {
            Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
            if (activityThreadClass == null) {
                return null;
            }
            Object activityThread = QuietReflector.callStatic(activityThreadClass,
                    "currentActivityThread");
            if (activityThread == null) {
                Log.w(TAG, NAME + ": no ActivityThread yet");
                return null;
            }
            Object current = QuietReflector.getField(activityThread, "mInstrumentation");
            if (!(current instanceof Instrumentation)) {
                Log.w(TAG, NAME + ": mInstrumentation is not an Instrumentation");
                return null;
            }

            mActivityThread = activityThread;
            mOriginal = (Instrumentation) current;
            if (current instanceof GuestInstrumentation) {
                // Another caller already prepared one; reuse it instead of copying its state onto
                // a second instance.
                mGuestInstrumentation = (GuestInstrumentation) current;
                return mGuestInstrumentation;
            }

            GuestInstrumentation replacement = new GuestInstrumentation();
            copyState((Instrumentation) current, replacement);
            mGuestInstrumentation = replacement;
            return replacement;
        } catch (Throwable error) {
            Log.w(TAG, NAME + ": prepare failed", error);
            return null;
        }
    }

    @Override
    public boolean install() {
        if (mInstalled) {
            return true;
        }
        Instrumentation replacement = prepare();
        if (replacement == null || mActivityThread == null) {
            return false;
        }
        if (replacement == mOriginal) {
            // Already a guest instrumentation: there is no field to write.
            mInstalled = true;
            return true;
        }
        if (!QuietReflector.setField(mActivityThread, "mInstrumentation", replacement)) {
            Log.w(TAG, NAME + ": cannot replace mInstrumentation");
            return false;
        }
        mInstalled = true;
        Log.i(TAG, NAME + ": installed");
        return true;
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
