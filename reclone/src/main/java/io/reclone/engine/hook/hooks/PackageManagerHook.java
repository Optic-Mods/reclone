package io.reclone.engine.hook.hooks;

import android.content.pm.PackageManager;
import android.util.Log;

import java.lang.reflect.Method;

import io.reclone.engine.hook.ClassInvocationStub;
import io.reclone.engine.hook.Hooks;
import io.reclone.engine.hook.MethodHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestPermissionState;

/**
 * Serves guest permission checks from the host's decisions.
 *
 * <p>The framework's {@code IPackageManager} answers {@code checkPermission} against the calling
 * uid, which is the host's uid, so a guest would otherwise inherit every permission the host holds.
 * Replacing the service with a proxy lets the guest see only what it was actually granted.
 *
 * <p>If the service cannot be replaced the hook reports failure and the process keeps the stock
 * behaviour; the engine records that permission virtualization is unavailable rather than
 * pretending it works.
 */
public final class PackageManagerHook extends ClassInvocationStub {

    public static final String NAME = "package-manager";

    private static final String TAG = "ReCloneHook";

    public PackageManagerHook() {
        super(NAME);
    }

    @Override
    protected Object getWho() {
        Class<?> activityThread = QuietReflector.findClass("android.app.ActivityThread");
        return activityThread != null
                ? QuietReflector.getStaticField(activityThread, "sPackageManager")
                : null;
    }

    @Override
    protected void inject(Object base, Object proxy) {
        Class<?> activityThread = QuietReflector.findClass("android.app.ActivityThread");
        if (activityThread == null) {
            return;
        }
        if (!QuietReflector.setStaticField(activityThread, "sPackageManager", proxy)) {
            Log.w(TAG, NAME + ": cannot replace ActivityThread.sPackageManager");
        }
        Object applicationPackageManager = QuietReflector.callStatic(activityThread,
                "getPackageManager");
        if (applicationPackageManager != null) {
            QuietReflector.setField(applicationPackageManager, "mPM", proxy);
        }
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

    @Hooks.ProxyMethod("checkSelfPermission")
    public static final class CheckSelfPermission extends MethodHook {

        public CheckSelfPermission() {
            super("checkSelfPermission");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            String permission = args != null && args.length > 0 ? (String) args[0] : null;
            return GuestPermissionState.checkResult(permission);
        }
    }

    /**
     * Rationale is reported as "not needed" for granted permissions and "needed" otherwise, which
     * matches what an app expects after a denial without "don't ask again".
     */
    @Hooks.ProxyMethod("shouldShowRequestPermissionRationale")
    public static final class ShouldShowRationale extends MethodHook {

        public ShouldShowRationale() {
            super("shouldShowRequestPermissionRationale");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            String permission = args != null && args.length > 0 ? (String) args[0] : null;
            return !GuestPermissionState.isGranted(permission);
        }
    }

    /**
     * The platform request must not reach the host's package manager directly: the dialog would be
     * attributed to the host and the result would never come back to the guest. Requests are
     * intercepted in {@code GuestInstrumentation} instead, so this only records the call.
     */
    @Hooks.ProxyMethod("requestPermissions")
    public static final class RequestPermissions extends MethodHook {

        public RequestPermissions() {
            super("requestPermissions");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            Log.i(TAG, NAME + ": requestPermissions intercepted; routing through the host UI");
            return null;
        }
    }

    /** Keeps the guest's permission list from being read as the host's. */
    @Hooks.ProxyMethod("getPackagesForUid")
    public static final class GetPackagesForUid extends MethodHook {

        public GetPackagesForUid() {
            super("getPackagesForUid");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) throws Throwable {
            io.reclone.engine.runtime.guest.GuestRuntime runtime =
                    io.reclone.engine.runtime.guest.GuestRuntime.get();
            if (runtime == null) {
                return method.invoke(who, args);
            }
            return new String[]{runtime.packageName()};
        }
    }

    /** True when the guest asked for a permission the host never declared. */
    static boolean isUnknown(String permission) {
        return !GuestPermissionState.isKnown(permission);
    }

    static int granted() {
        return PackageManager.PERMISSION_GRANTED;
    }

    static int denied() {
        return PackageManager.PERMISSION_DENIED;
    }
}
