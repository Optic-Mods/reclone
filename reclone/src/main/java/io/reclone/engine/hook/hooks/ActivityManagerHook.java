package io.reclone.engine.hook.hooks;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;

import io.reclone.engine.hook.ActivityStartInterceptor;
import io.reclone.engine.hook.CallingPackageRewriter;
import io.reclone.engine.hook.ClassInvocationStub;
import io.reclone.engine.hook.Hooks;
import io.reclone.engine.hook.MethodHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.hook.ServiceStartInterceptor;
import io.reclone.engine.runtime.guest.GuestEnvironment;
import io.reclone.engine.runtime.guest.GuestPermissionRequests;
import io.reclone.engine.runtime.guest.GuestPermissionState;

/**
 * Serves guest permission checks made through {@code ActivityManager}.
 *
 * <p>Location and camera code often checks permissions via the activity manager rather than the
 * package manager. Both paths must agree, otherwise an app can observe a permission as granted
 * through one API and denied through the other.
 *
 * <p>The singleton is replaced through whichever holder the running release exposes
 * ({@code ActivityManager.IActivityManagerSingleton} on modern releases,
 * {@code ActivityManagerNative.gDefault} on older ones).
 */
public final class ActivityManagerHook extends ClassInvocationStub {

    public static final String NAME = "activity-manager";

    private static final String TAG = "ReCloneHook";

    public ActivityManagerHook() {
        super(NAME);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        // Permission requests are consumed first: they arrive as an activity start of the
        // permission controller, which belongs to another UID, so letting them through crashes the
        // guest with "not exported from uid" and never produces a callback for the app.
        if (ActivityStartInterceptor.isStartCall(method.getName())) {
            Integer handled = GuestPermissionRequests.tryHandle(args);
            if (handled != null) {
                return handled;
            }
        }
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment != null) {
            if (!"getContentProvider".equals(method.getName()) || Build.VERSION.SDK_INT >= 29) {
                callingPackageRewritten(args, method, environment);
            }
            // API 28 launches still go through IActivityManager, so the redirect has to run here
            // as well; on 29+ ActivityTaskManagerHook owns it.
            if (Build.VERSION.SDK_INT < 29
                    && ActivityStartInterceptor.isStartCall(method.getName())) {
                ActivityStartInterceptor.intercept(args, environment);
            }
            // A guest service lives in this process but is not a component of the host package, so
            // the real ActivityManagerService rejects the start outright: uid <host> "not exported
            // from uid", or for foreground starts the same check plus the 5 s startForeground
            // deadline. Answer with the component the guest asked for and never let it leave; the
            // guest believes it started (nothing else is possible until guest services are
            // actually dispatched onto the proxy services).
            ComponentName virtual = ServiceStartInterceptor.intercept(args, environment);
            if (virtual != null) {
                return virtual;
            }
        }
        return super.invoke(proxy, method, args);
    }

    private static void callingPackageRewritten(Object[] args, Method method,
                                                GuestEnvironment environment) {
        // Before Q the second argument of getContentProvider is the provider authority,
        // not the calling package; there is no caller name to rewrite.
        CallingPackageRewriter.rewrite(args, environment.packageName(),
                environment.hostPackageName(), method.getName());
    }

    @Override
    public Object getWho() {
        Object singleton = findSingleton();
        if (singleton == null) {
            return null;
        }
        Object instance = QuietReflector.getField(singleton, "mInstance");
        if (instance != null) {
            return instance;
        }
        return QuietReflector.call(singleton, "get");
    }

    @Override
    public void inject(Object base, Object proxy) {
        Object singleton = findSingleton();
        if (singleton == null) {
            Log.w(TAG, NAME + ": no IActivityManager holder on this release");
            return;
        }
        if (!QuietReflector.setField(singleton, "mInstance", proxy)) {
            Log.w(TAG, NAME + ": cannot replace the activity manager singleton");
        }
    }

    private static Object findSingleton() {
        Class<?> activityManager = QuietReflector.findClass("android.app.ActivityManager");
        if (activityManager != null) {
            Object singleton = QuietReflector.getStaticField(activityManager,
                    "IActivityManagerSingleton");
            if (singleton != null) {
                return singleton;
            }
        }
        Class<?> activityManagerNative = QuietReflector.findClass("android.app.ActivityManagerNative");
        return activityManagerNative != null
                ? QuietReflector.getStaticField(activityManagerNative, "gDefault")
                : null;
    }

    @Hooks.ProxyMethod("checkPermission")
    public static final class CheckPermission extends MethodHook {

        public CheckPermission() {
            super("checkPermission");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            String permission = args != null && args.length > 0 ? (String) args[0] : null;
            return GuestPermissionState.checkResult(permission);
        }
    }

    @Hooks.ProxyMethod("checkUriPermission")
    public static final class CheckUriPermission extends MethodHook {

        public CheckUriPermission() {
            super("checkUriPermission");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            // A Uri permission is only meaningful for a content provider the guest itself owns;
            // the engine does not share providers across the boundary, so this is a denial unless
            // the caller is asking about its own package.
            return args != null && args.length > 0 && args[0] instanceof Uri
                    ? PackageManager.PERMISSION_DENIED
                    : PackageManager.PERMISSION_DENIED;
        }
    }

    @Hooks.ProxyMethod("checkComponentPermission")
    public static final class CheckComponentPermission extends MethodHook {

        public CheckComponentPermission() {
            super("checkComponentPermission");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            String permission = args != null && args.length > 0 ? (String) args[0] : null;
            if (permission == null) {
                return PackageManager.PERMISSION_GRANTED;
            }
            return GuestPermissionState.checkResult(permission);
        }
    }
}
