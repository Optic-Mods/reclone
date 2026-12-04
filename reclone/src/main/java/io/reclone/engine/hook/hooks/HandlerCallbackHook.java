package io.reclone.engine.hook.hooks;

import android.os.Handler;
import android.os.Message;
import android.util.Log;

import io.reclone.engine.hook.IHook;
import io.reclone.engine.hook.QuietReflector;

/**
 * Java half of the launch interception: installs a {@link Handler.Callback} on
 * {@code ActivityThread.mH}.
 *
 * <p>All rewriting lives in {@link LaunchRewriter}, shared with the native fallback. This class
 * only deals with acquiring {@code mH} and preserving whatever callback was already installed.
 *
 * <p>When {@link #install()} returns {@code false} the guest runtime hands the job to
 * {@link NativeActivityThreadFallback}, which performs the same field write through JNI.
 */
public final class HandlerCallbackHook implements IHook {

    public static final String NAME = "handler-callback";

    private static final String TAG = "ReCloneHook";

    private Handler mHandler;
    private Handler.Callback mOriginal;
    private volatile boolean mInstalled;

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
            Object handler = QuietReflector.getField(activityThread, "mH");
            if (!(handler instanceof Handler)) {
                Log.w(TAG, NAME + ": mH is not a Handler");
                return false;
            }

            mHandler = (Handler) handler;
            // Handler.getCallback()/setCallback() are hidden API and absent from the SDK stubs, so
            // the field is the only portable route. A refusal is non-fatal: the caller falls back
            // to the native installer instead of launching without rewriting.
            Object existing = QuietReflector.getField(mHandler, "mCallback");
            mOriginal = existing instanceof Handler.Callback ? (Handler.Callback) existing : null;
            if (!QuietReflector.setField(mHandler, "mCallback", new Interceptor())) {
                Log.w(TAG, NAME + ": cannot replace Handler.mCallback");
                mHandler = null;
                return false;
            }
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
        if (mHandler != null) {
            QuietReflector.setField(mHandler, "mCallback", mOriginal);
        }
        mInstalled = false;
    }

    private final class Interceptor implements Handler.Callback {

        @Override
        public boolean handleMessage(Message message) {
            LaunchRewriter.rewrite(message);
            return mOriginal != null && mOriginal.handleMessage(message);
        }
    }
}
