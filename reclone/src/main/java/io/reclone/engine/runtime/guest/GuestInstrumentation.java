package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.virtual.VirtualLaunchExtras;

/**
 * Instrumentation that creates guest activities with the guest classloader and resources.
 *
 * <p>The launch record itself stays host-identified (it keeps the proxy component and its
 * {@code ActivityInfo}), because the framework derives the process package — and with it the
 * caller identity every system service validates against the real UID — from that record. Putting
 * the guest package there made {@code AppOpsManager.checkPackage} reject every provider call with
 * "Package &lt;guest&gt; does not belong to &lt;host uid&gt;". The guest activity class therefore
 * travels in the intent extra and is instantiated here instead.
 *
 * <p>Once the framework has attached the activity (which is where the window and its settings are
 * created, under the host identity), the activity's base context is swapped for the guest one: app
 * code then sees the guest package, resources and data directories, while {@code getContentResolver},
 * {@code getOpPackageName} and {@code getAttributionSource} keep delegating to the host base, so
 * system calls still carry the identity the system expects.
 *
 * <p>Every override degrades to the stock behaviour when the guest environment is not ready, so a
 * failed bootstrap produces a working (if less virtualized) activity rather than a crash.
 *
 * <p>Only methods that are part of the public SDK are overridden. {@code execStartActivity} is the
 * one that would let the engine route {@code requestPermissions} to the host's dialog, but it is
 * {@code @hide} on every release: overriding it compiles to nothing (a subclass method that the
 * framework never dispatches to) or fails to build. Permission <em>requests</em> therefore go to
 * the platform and are answered with a denial, while permission <em>decisions</em> stay fully
 * virtualized through {@link GuestPermissionState} and the package/activity/app-ops hooks.
 */
public class GuestInstrumentation extends Instrumentation {

    private static final String TAG = "ReCloneGuest";

    @Override
    public Activity newActivity(ClassLoader cl, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment != null && environment.isReady() && isVirtualLaunch(intent, environment)) {
            String guestClass = VirtualLaunchExtras.guestActivity(intent);
            if (guestClass == null || guestClass.isEmpty()) {
                guestClass = environment.launchActivityClassName();
            }
            if (guestClass != null && !guestClass.isEmpty()) {
                return super.newActivity(environment.classLoader(), guestClass, intent);
            }
            Log.w(TAG, "virtual launch without a guest activity class; using " + className);
        }
        return super.newActivity(cl, className, intent);
    }

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle) {
        applyGuestConfiguration(activity);
        super.callActivityOnCreate(activity, icicle);
    }

    @Override
    public void callActivityOnNewIntent(Activity activity, Intent intent) {
        applyGuestConfiguration(activity);
        super.callActivityOnNewIntent(activity, intent);
    }

    /** True when this launch is a proxy launch for this guest, in any of the shapes it can take. */
    private boolean isVirtualLaunch(Intent intent, GuestEnvironment environment) {
        if (intent == null) {
            return false;
        }
        String guestActivity = VirtualLaunchExtras.guestActivity(intent);
        if (guestActivity != null && !guestActivity.isEmpty()) {
            return true;
        }
        ComponentName component = intent.getComponent();
        return component != null && environment.isProxyComponent(component);
    }

    /**
     * Gives the activity the guest's identity without changing the process identity.
     *
     * <p>{@code mBase} lives on {@code ContextThemeWrapper}; if a release renames it, the activity
     * still runs with host paths instead of failing, which is why nothing here throws.
     */
    private void applyGuestConfiguration(Activity activity) {
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment == null || !environment.isReady()) {
            return;
        }
        try {
            Context guestContext = environment.guestContext();
            if (guestContext != null) {
                QuietReflector.setField(activity, "mBase", guestContext);
            }
            // Activity.getApplication() reads this field directly, so it keeps returning the host
            // Application until it is written here. That is what kills Compose apps: the
            // AndroidViewModel factory passes it to a constructor expecting the guest class and
            // throws "ReCloneApplication cannot be cast to <guest app class>".
            android.app.Application guestApplication = environment.guestApplication();
            if (guestApplication != null
                    && !QuietReflector.setField(activity, "mApplication", guestApplication)) {
                // getApplication() stays on the host instance when this is refused, which shows up
                // as a ClassCastException in the guest rather than as a launch failure.
                Log.w(TAG, "cannot correct Activity.mApplication (hidden-API refused)");
            }
            Resources resources = environment.resources();
            if (resources != null) {
                QuietReflector.setField(activity, "mResources", resources);
            }
            int theme = environment.themeResource();
            if (theme != 0) {
                activity.setTheme(theme);
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot apply guest resources to " + activity.getClass().getName(), error);
        }
    }
}
