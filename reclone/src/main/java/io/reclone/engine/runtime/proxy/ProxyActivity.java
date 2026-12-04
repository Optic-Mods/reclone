package io.reclone.engine.runtime.proxy;

import android.app.Activity;
import android.os.Bundle;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.runtime.guest.GuestRuntime;
import io.reclone.engine.virtual.VirtualLaunchExtras;

/**
 * Declared proxy activity, one per slot, living in {@code :guestN}.
 *
 * <p>Normally this class never runs: {@code HandlerCallbackHook} rewrites the launch to the guest's
 * real activity before the framework instantiates anything, and that rewrite is what makes the
 * guest screen appear inside the guest process.
 *
 * <p>If it does run, the rewrite did not happen (unsupported release, failed hook). Finishing
 * immediately and logging the reason is the honest outcome: showing an empty window would look
 * like a hung app, and pretending the guest started would hide a real failure.
 */
public class ProxyActivity extends Activity {

    private static final String TAG = "ReCloneProxy";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            GuestRuntime runtime = GuestRuntime.get();
            Log.w(TAG, "proxy activity was not rewritten; guest="
                    + (runtime != null ? runtime.describe() : "not bootstrapped")
                    + " target=" + VirtualLaunchExtras.guestActivity(getIntent()));
        } catch (Throwable error) {
            Log.e(TAG, "could not report the un-rewritten launch", error);
        }
        finish();
    }
}
