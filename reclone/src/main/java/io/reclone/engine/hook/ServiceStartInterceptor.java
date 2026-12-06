package io.reclone.engine.hook;

import android.content.ComponentName;
import android.content.Intent;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.runtime.guest.GuestEnvironment;

/**
 * Keeps a guest's {@code startService} / {@code startForegroundService} calls inside the guest.
 *
 * <p>A guest runs inside the host process, so its own component names do not exist in the host
 * package. Letting such an intent reach the real {@code ActivityManagerService} fails its component
 * check and throws {@code SecurityException: Not allowed to start service Intent { ... } without
 * permission ... not exported from uid N} on the calling (main) thread. Because the call is usually
 * made from UI or lifecycle code, the exception is uncaught and kills the whole host process — the
 * app "closes itself" a second after launching.
 *
 * <p>Recovering the call is the only requirement here: the guest service is virtual, and a virtual
 * component must never reach the system. The call is therefore reported as successful to the caller
 * instead of being forwarded. Dispatching the start onto a real proxy service would be wrong for a
 * second reason: {@code startForegroundService} obliges the target to call
 * {@code startForeground} within a few seconds, and a proxy that does not implement the guest's
 * service would be killed with "did not then call Service.startForeground()".
 */
public final class ServiceStartInterceptor {

    private static final String TAG = "ReCloneHook";

    private ServiceStartInterceptor() {
    }

    /**
     * Answers a service start aimed at the guest instead of forwarding it.
     *
     * @return the {@link ComponentName} to report back to the caller, or {@code null} when the call
     *         is not a guest service start and must proceed normally.
     */
    public static ComponentName intercept(Object[] args, GuestEnvironment environment) {
        if (args == null || environment == null || !environment.isReady()) {
            return null;
        }
        for (Object arg : args) {
            if (!(arg instanceof Intent)) {
                continue;
            }
            ComponentName target = guestServiceTarget((Intent) arg, environment);
            if (target != null) {
                // Reported as started: the caller only sees a non-null ComponentName. Anything else
                // makes apps retry the start forever or crash on a null check.
                Log.i(TAG, "virtual service start " + target.flattenToShortString()
                        + " (kept inside the guest)");
                return target;
            }
        }
        return null;
    }

    /** The component when the intent starts a service owned by the guest package. */
    private static ComponentName guestServiceTarget(Intent intent, GuestEnvironment environment) {
        ComponentName component = intent.getComponent();
        if (component != null) {
            return environment.packageName().equals(component.getPackageName()) ? component : null;
        }
        // An implicit start has no component to report back, and synthesising one would hand the
        // caller a name for a service that does not exist. The guest's package is still logged so
        // an implicit start that fails later can be traced to its origin.
        if (environment.packageName().equals(intent.getPackage())) {
            Log.w(TAG, "implicit guest service start " + intent.getAction()
                    + " left to the system: no component to answer for");
        }
        return null;
    }
}
