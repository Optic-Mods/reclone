package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.ActivityStartInterceptor;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.virtual.PendingActivityPool;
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
 * <p>Only methods that are part of the public SDK are overridden, and the list is short on
 * purpose: {@code Instrumentation} exposes no {@code callActivityOnActivityResult}, and
 * {@code execStartActivity} is {@code @hide} on every release, so overriding either compiles to
 * nothing or fails the build. Permission <em>requests</em> are captured one layer deeper, in the
 * {@code IActivityTaskManager} start hook, which hands them to {@link GuestPermissionRequests};
 * permission <em>decisions</em> stay virtualized through {@code GuestPermissionState} and the
 * package/activity/app-ops hooks.
 */
public class GuestInstrumentation extends Instrumentation {

    private static final String TAG = "ReCloneGuest";

    /**
     * Activity currently in the resumed state.
     *
     * <p>Permission requests are answered by the host and delivered back asynchronously, long
     * after the call that started them; this is how the result finds the activity that asked.
     * Weak, because a guest activity must never be kept alive by the engine.
     */
    private static volatile java.lang.ref.WeakReference<Activity> sResumed;

    /** The activity that most recently resumed, or {@code null} when none is alive. */
    public static Activity currentActivity() {
        java.lang.ref.WeakReference<Activity> reference = sResumed;
        return reference != null ? reference.get() : null;
    }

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
                // getActivityInfo() is asked with the proxy's component, so remember which guest
                // activity this proxy stands for. NativeActivity learns its native library name
                // from the activity's <meta-data>, which only the guest's manifest declares.
                GuestActivityRegistry.register(className, guestClass);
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

    /**
     * Variant the framework uses when the launch record carries a persistent state.
     *
     * <p>Missing this override was a silent hole: {@code ActivityThread} picks this form whenever
     * {@code persistentState} is non-null, and because it did not exist here the guest classloader,
     * resources, theme and application were never applied to that activity at all.
     */
    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle,
                                     android.os.PersistableBundle persistentState) {
        applyGuestConfiguration(activity);
        super.callActivityOnCreate(activity, icicle, persistentState);
    }

    @Override
    public void callActivityOnPostCreate(Activity activity, Bundle icicle) {
        applyGuestConfiguration(activity);
        super.callActivityOnPostCreate(activity, icicle);
    }

    @Override
    public void callActivityOnPostCreate(Activity activity, Bundle icicle,
                                         android.os.PersistableBundle persistentState) {
        applyGuestConfiguration(activity);
        super.callActivityOnPostCreate(activity, icicle, persistentState);
    }

    @Override
    public void callActivityOnRestoreInstanceState(Activity activity, Bundle state) {
        applyGuestConfiguration(activity);
        super.callActivityOnRestoreInstanceState(activity, state);
    }

    @Override
    public void callActivityOnRestoreInstanceState(Activity activity, Bundle state,
                                                   android.os.PersistableBundle persistentState) {
        applyGuestConfiguration(activity);
        super.callActivityOnRestoreInstanceState(activity, state, persistentState);
    }

    @Override
    public void callActivityOnStart(Activity activity) {
        applyGuestConfiguration(activity);
        super.callActivityOnStart(activity);
    }

    @Override
    public void callActivityOnRestart(Activity activity) {
        applyGuestConfiguration(activity);
        super.callActivityOnRestart(activity);
    }

    @Override
    public void callActivityOnResume(Activity activity) {
        // Re-applied because an activity can come back from the stopped state after the guest
        // runtime replaced its base context, and a stale host theme would repaint the black bars.
        applyGuestConfiguration(activity);
        sResumed = new java.lang.ref.WeakReference<>(activity);
        super.callActivityOnResume(activity);
    }

    @Override
    public void callActivityOnPause(Activity activity) {
        super.callActivityOnPause(activity);
    }

    @Override
    public void callActivityOnStop(Activity activity) {
        // The guest shares the host process, so anything it throws in a lifecycle callback takes
        // ReClone down with it. A real app gets its own process and dies alone; keep that isolation.
        try {
            super.callActivityOnStop(activity);
        } catch (Throwable error) {
            Log.w(TAG, "guest threw in onStop: " + error);
        }
    }

    @Override
    public void callActivityOnSaveInstanceState(Activity activity, Bundle state) {
        super.callActivityOnSaveInstanceState(activity, state);
    }

    @Override
    public void callActivityOnSaveInstanceState(Activity activity, Bundle state,
                                                android.os.PersistableBundle persistentState) {
        super.callActivityOnSaveInstanceState(activity, state, persistentState);
    }

    @Override
    public void callActivityOnUserLeaving(Activity activity) {
        super.callActivityOnUserLeaving(activity);
    }

    @Override
    public void callActivityOnDestroy(Activity activity) {
        java.lang.ref.WeakReference<Activity> reference = sResumed;
        if (reference != null && reference.get() == activity) {
            sResumed = null;
        }
        super.callActivityOnDestroy(activity);
        // Give the spare proxy back so a long-running guest does not exhaust the pool.
        try {
            Intent intent = activity.getIntent();
            String proxy = intent != null
                    ? intent.getStringExtra(ActivityStartInterceptor.PROXY_COMPONENT) : null;
            if (proxy != null) {
                PendingActivityPool.release(proxy);
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot release a pending activity", error);
        }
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
            String guestClass = VirtualLaunchExtras.guestActivity(activity.getIntent());
            GuestTheme.apply(activity, environment, guestClass);
            // The guest created this intent with its own component; the framework only ever saw
            // the proxy one. Give the app back the intent it built, so getIntent().getComponent()
            // does not expose the redirect.
            restoreOriginalComponent(activity);
        } catch (Throwable error) {
            Log.w(TAG, "cannot apply guest resources to " + activity.getClass().getName(), error);
        }
    }

    /**
     * Puts the guest's own component back on the intent the activity carries.
     *
     * <p>The redirect replaced it with a proxy component; without this, {@code getIntent()
     * .getComponent()} would hand the app a component from the host package, which some SDKs
     * compare against their own (to detect being launched from a notification, for example).
     * The activity is already attached, so only its private intent is touched — not the launch
     * record the framework still needs.
     */
    private void restoreOriginalComponent(Activity activity) {
        Intent launched = activity.getIntent();
        ComponentName original = ActivityStartInterceptor.originalComponent(launched);
        if (original == null) {
            return;
        }
        Intent restored = new Intent(launched);
        restored.setComponent(original);
        activity.setIntent(restored);
    }
}
