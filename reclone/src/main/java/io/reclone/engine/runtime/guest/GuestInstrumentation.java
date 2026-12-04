package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.IBinder;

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
 */
public class GuestInstrumentation extends Instrumentation {

    private static final String TAG = "ReCloneGuest";

    private static final String ACTION_REQUEST_PERMISSIONS =
            "android.content.pm.action.REQUEST_PERMISSIONS";

    /**
     * Permission requests are handed to the host. Installed by the permission layer; a null
     * dispatcher means "no host UI available", in which case the request is refused instead of
     * being silently granted.
     */
    public interface PermissionDispatcher {
        boolean requestPermissions(Activity activity, String[] permissions, int requestCode);
    }

    private static volatile PermissionDispatcher sPermissionDispatcher;

    /** Activity waiting for a permission answer, and the code it used. */
    private static volatile Activity sWaitingActivity;
    private static volatile int sWaitingRequestCode;

    public static void setPermissionDispatcher(PermissionDispatcher dispatcher) {
        sPermissionDispatcher = dispatcher;
    }

    /**
     * Delivers a host decision to the activity that asked for it.
     *
     * <p>The platform normally calls {@code onRequestPermissionsResult} itself; because the request
     * is routed through the host, the guest has to replay that callback with the same request code
     * or {@code Activity.mHasCurrentPermissionsRequest} would stay set and later requests would be
     * dropped.
     */
    public static void deliverPermissionResult(int requestId, String[] permissions,
                                               int[] grantResults) {
        Activity activity = sWaitingActivity;
        int requestCode = sWaitingRequestCode;
        if (activity == null) {
            Log.w(TAG, "permission result " + requestId + " has no waiting activity");
            return;
        }
        sWaitingActivity = null;
        activity.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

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

    @Override
    public ActivityResult execStartActivity(Context who,
                                            IBinder contextThread,
                                            IBinder token,
                                            Activity target,
                                            Intent intent,
                                            int requestCode,
                                            Bundle options) {
        if (isPermissionRequest(intent) && target != null) {
            String[] permissions = intent.getStringArrayExtra(
                    "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES");
            // Remember who is waiting before handing the request to the host, so the answer can be
            // replayed to the right activity and request code.
            sWaitingActivity = target;
            sWaitingRequestCode = requestCode;
            PermissionDispatcher dispatcher = sPermissionDispatcher;
            if (dispatcher != null && permissions != null
                    && dispatcher.requestPermissions(target, permissions, requestCode)) {
                // Handled by the host: the framework must not also start the platform dialog.
                return null;
            }
            Log.w(TAG, "permission request cannot be routed to the host; refusing");
            denyPermissions(target, permissions, requestCode);
            return null;
        }
        return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options);
    }

    private boolean isPermissionRequest(Intent intent) {
        return intent != null && ACTION_REQUEST_PERMISSIONS.equals(intent.getAction());
    }

    private void denyPermissions(Activity activity, String[] permissions, int requestCode) {
        if (permissions == null) {
            return;
        }
        int[] results = new int[permissions.length];
        java.util.Arrays.fill(results, android.content.pm.PackageManager.PERMISSION_DENIED);
        activity.onRequestPermissionsResult(requestCode, permissions, results);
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
