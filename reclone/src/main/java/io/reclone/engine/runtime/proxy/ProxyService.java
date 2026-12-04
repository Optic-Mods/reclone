package io.reclone.engine.runtime.proxy;

import android.content.Intent;

import io.reclone.engine.runtime.GuestProcessService;
import io.reclone.engine.runtime.guest.GuestRuntime;

/**
 * Declared proxy service, one per slot, living in {@code :guestN}.
 *
 * <p>The host starts this service to force the platform to fork the guest process. Bootstrapping
 * happens here, before the service reports to the host, so the process is already isolated and
 * hooked by the time the host believes it is ready.
 */
public class ProxyService extends GuestProcessService {

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && GuestRuntime.get() == null) {
            GuestRuntime.bootstrap(this, intent);
        }
        return super.onStartCommand(intent, flags, startId);
    }
}
