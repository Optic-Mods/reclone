package io.reclone.engine.hook.hooks;

import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;

import io.reclone.engine.hook.ActivityStartInterceptor;
import io.reclone.engine.hook.CallingPackageRewriter;
import io.reclone.engine.hook.ClassInvocationStub;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestEnvironment;
import io.reclone.engine.runtime.guest.GuestPermissionRequests;

/**
 * Redirects in-guest activity starts to the spare proxy activities.
 *
 * <p>Every activity start on API 29+ goes through {@code ActivityTaskManager.getService()}, whose
 * instance is held by {@code ActivityTaskManager.IActivityTaskManagerSingleton}. That is a
 * different singleton from the {@code IActivityManager} one {@link ActivityManagerHook} already
 * wraps, which is why in-guest starts used to reach the real system service untouched and die with
 * {@code Permission Denial: ... not exported from uid ...}.
 *
 * <p>On API 28 {@code Instrumentation.execStartActivity} still calls {@code ActivityManager}, so
 * the same interceptor runs there too; both paths share {@link ActivityStartInterceptor}.
 *
 * <p>Only the {@code startActivity*} entry points are touched. The task manager exposes many other
 * methods whose {@code String} arguments are package names that must keep pointing at the guest,
 * and a broad rewrite there would break them.
 */
public final class ActivityTaskManagerHook extends ClassInvocationStub {

    public static final String NAME = "activity-task-manager";

    private static final String TAG = "ReCloneHook";

    public ActivityTaskManagerHook() {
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
        if (environment != null
                && environment.isReady()
                && ActivityStartInterceptor.isStartCall(method.getName())) {
            // The caller argument is validated against the real UID, so it must name the host
            // package; the redirect below then keeps the start inside our own components.
            CallingPackageRewriter.rewrite(args, environment.packageName(),
                    environment.hostPackageName(), method.getName());
            ActivityStartInterceptor.intercept(args, environment);
        }
        return super.invoke(proxy, method, args);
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
            Log.w(TAG, NAME + ": no IActivityTaskManager holder on this release");
            return;
        }
        if (!QuietReflector.setField(singleton, "mInstance", proxy)) {
            Log.w(TAG, NAME + ": cannot replace the task manager singleton");
        }
    }

    @Override
    public int minimumApiLevel() {
        // Pre-29 launches never reach ActivityTaskManager; ActivityManagerHook covers those.
        return 29;
    }

    private static Object findSingleton() {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        Class<?> activityTaskManager = QuietReflector.findClass("android.app.ActivityTaskManager");
        return activityTaskManager != null
                ? QuietReflector.getStaticField(activityTaskManager, "IActivityTaskManagerSingleton")
                : null;
    }
}
