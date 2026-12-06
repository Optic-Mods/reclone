package io.reclone.engine.hook.hooks;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import java.lang.reflect.Method;

import io.reclone.engine.hook.ClassInvocationStub;
import io.reclone.engine.hook.Hooks;
import io.reclone.engine.hook.MethodHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestActivityRegistry;
import io.reclone.engine.runtime.guest.GuestEnvironment;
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
    public Object getWho() {
        Class<?> activityThread = QuietReflector.findClass("android.app.ActivityThread");
        return activityThread != null
                ? QuietReflector.getStaticField(activityThread, "sPackageManager")
                : null;
    }

    @Override
    public void inject(Object base, Object proxy) {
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

    /**
     * An explicit per-guest decision (the user answered a dialog for this clone) always wins.
     * With no decision we must NOT invent a denial: the guest runs inside the host process under
     * the host UID, so the real service is the only authority on whether that permission is
     * genuinely held. Answering DENIED from an empty map is what broke every app whose host had
     * already been granted the permission.
     */
    private static Object resolve(String permission, Object who, Method method, Object[] args) {
        if (GuestPermissionState.isKnown(permission)) {
            return GuestPermissionState.checkResult(permission);
        }
        try {
            return method.invoke(who, args);
        } catch (Throwable error) {
            io.reclone.engine.diagnostics.Log.w(TAG,
                    "check " + permission + ": host delegate failed: " + error);
            return android.content.pm.PackageManager.PERMISSION_DENIED;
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
            return resolve(permission, who, method, args);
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
            return resolve(permission, who, method, args);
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

    /**
     * The guest resolves its activity through a host proxy component, so a plain lookup answers for
     * the <em>proxy</em> and the guest's declared {@code <meta-data>} is lost. {@code NativeActivity}
     * reads {@code android.app.lib_name} from there and falls back to {@code "main"}, which is why a
     * guest whose entry library is named anything else died in {@code onCreate} with
     * "Unable to find native library main". Answer from the guest's own manifest when we can.
     */
    @Hooks.ProxyMethod("getActivityInfo")
    public static final class GetActivityInfo extends MethodHook {

        public GetActivityInfo() {
            super("getActivityInfo");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) {
            Object result;
            try {
                result = method.invoke(who, args);
            } catch (Throwable error) {
                io.reclone.engine.diagnostics.Log.w(TAG,
                        "getActivityInfo: host delegate failed: " + error);
                return null;
            }
            if (result instanceof ActivityInfo) {
                fill((ActivityInfo) result, args);
            }
            return result;
        }

        private static void fill(ActivityInfo info, Object[] args) {
            try {
                if (!GuestEnvironment.isReady()) {
                    return;
                }
                GuestEnvironment environment = GuestEnvironment.get();
                String className = requestedClass(args, environment);
                if (className == null) {
                    return;
                }
                ActivityInfo declared = environment.activityInfoFor(className);
                if (declared == null) {
                    return;
                }
                if (info.metaData == null || info.metaData.isEmpty()) {
                    info.metaData = declared.metaData;
                }
            } catch (Throwable error) {
                io.reclone.engine.diagnostics.Log.w(TAG, "getActivityInfo: " + error);
            }
        }

        /**
         * The class name the caller means: a running proxy maps back to its guest activity, and a
         * component that already names the guest package is taken as-is.
         */
        private static String requestedClass(Object[] args, GuestEnvironment environment) {
            if (args == null || args.length == 0 || !(args[0] instanceof ComponentName)) {
                return null;
            }
            ComponentName component = (ComponentName) args[0];
            String guest = GuestActivityRegistry.guestClassFor(component.getClassName());
            if (guest != null) {
                return guest;
            }
            return environment.packageName().equals(component.getPackageName())
                    ? component.getClassName() : null;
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
