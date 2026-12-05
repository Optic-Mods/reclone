package io.reclone.engine.runtime.proxy;

import android.content.Intent;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.runtime.GuestProcessService;
import io.reclone.engine.runtime.guest.GuestRuntime;

/**
 * Declared proxy service, one per slot, living in {@code :guestN}.
 *
 * <p>The host starts this service to force the platform to fork the guest process. Bootstrapping
 * happens here, before the service reports to the host, so the process is already isolated and
 * hooked by the time the host believes it is ready.
 *
 * <p>A failing bootstrap must not escape this method: an exception thrown out of
 * {@code onStartCommand} is an uncaught exception on the main thread, and the platform answers it by
 * killing the process. The host then sees a guest that registered and instantly died ("The virtual
 * process stopped unexpectedly") with no clue why, because a crash trace is written under a logcat
 * tag the engine does not collect. Catching it here reports the failure through the normal channel
 * and leaves the process alive so the report can reach the host.
 */
public class ProxyService extends GuestProcessService {

    private static final String TAG = "ReCloneProxyService";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && GuestRuntime.get() == null) {
            try {
                GuestRuntime.bootstrap(this, intent);
            } catch (Throwable error) {
                Log.e(TAG, "guest bootstrap failed", error);
            }
        }
        return super.onStartCommand(intent, flags, startId);
    }
}
