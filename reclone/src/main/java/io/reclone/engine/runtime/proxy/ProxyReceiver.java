package io.reclone.engine.runtime.proxy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import io.reclone.engine.diagnostics.Log;

/**
 * Declared proxy receiver, one per slot, living in {@code :guestN}.
 *
 * <p>Guest broadcast receivers are not dispatched yet: doing that correctly requires resolving the
 * guest's declared receivers and remapping their intents, which the component table does not
 * expose today. The stub exists so the process and the component namespace are already in place,
 * and it logs rather than silently dropping the broadcast.
 */
public class ProxyReceiver extends BroadcastReceiver {

    private static final String TAG = "ReCloneProxy";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            Log.install(context);
            Log.i(TAG, "broadcast received in guest process: "
                    + (intent != null ? intent.getAction() : "null"));
        } catch (Throwable error) {
            android.util.Log.w(TAG, "guest receiver failed", error);
        }
    }
}
