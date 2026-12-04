package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.QuietReflector;

/**
 * Instrumentation that creates guest activities with the guest classloader and resources.
 *
 * <p>The framework instantiates activities through {@code Instrumentation.newActivity}, so this is
 * the single place where "the class comes from the virtual APK, not from the host" is enforced.
 * Lifecycle calls also apply the guest resources and theme before {@code onCreate}, which is why
 * guest layouts inflate with guest dimensions and styles.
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
        ClassLoader loader = cl;
        if (environment != null && environment.isReady() && isGuestIntent(intent, environment)) {
            loader = environment.classLoader();
        }
        return super.newActivity(loader, className, intent);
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

    private boolean isGuestIntent(Intent intent, GuestEnvironment environment) {
        if (intent == null || intent.getComponent() == null) {
            return false;
        }
        return environment.packageName().equals(intent.getComponent().getPackageName());
    }

    /**
     * Swaps in the guest resources and theme before the activity's own {@code onCreate} runs.
     * {@code mResources} lives on {@code ContextThemeWrapper}; if a release renames it, the
     * activity still runs with host resources instead of failing.
     */
    private void applyGuestConfiguration(Activity activity) {
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment == null || !environment.isReady()) {
            return;
        }
        try {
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
