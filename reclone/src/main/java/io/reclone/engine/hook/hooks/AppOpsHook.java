package io.reclone.engine.hook.hooks;

import android.app.AppOpsManager;
import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import io.reclone.engine.hook.ClassInvocationStub;
import io.reclone.engine.hook.Hooks;
import io.reclone.engine.hook.MethodHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestPermissionState;
import io.reclone.engine.runtime.guest.GuestRuntime;

/**
 * Applies guest permission decisions to app-ops.
 *
 * <p>Modern Android answers several "may I use this?" questions through {@code AppOpsManager}
 * rather than {@code checkPermission} (camera, microphone, location). Those calls reach the host's
 * app-ops service, which only knows the host uid, so without this hook a guest would be allowed
 * operations whose permission the user denied.
 *
 * <p>Only op names with a known permission mapping are intercepted; anything else is delegated to
 * the original service, so the hook cannot break unrelated behaviour.
 */
public final class AppOpsHook extends ClassInvocationStub {

    public static final String NAME = "app-ops";

    private static final String TAG = "ReCloneHook";

    /** App-op name to permission mapping for the operations that gate real user data. */
    private static final Map<String, String> OP_TO_PERMISSION = new HashMap<>();

    static {
        OP_TO_PERMISSION.put("android:coarse_location", "android.permission.ACCESS_COARSE_LOCATION");
        OP_TO_PERMISSION.put("android:fine_location", "android.permission.ACCESS_FINE_LOCATION");
        OP_TO_PERMISSION.put("android:camera", "android.permission.CAMERA");
        OP_TO_PERMISSION.put("android:record_audio", "android.permission.RECORD_AUDIO");
        OP_TO_PERMISSION.put("android:read_contacts", "android.permission.READ_CONTACTS");
        OP_TO_PERMISSION.put("android:write_contacts", "android.permission.WRITE_CONTACTS");
        OP_TO_PERMISSION.put("android:read_call_log", "android.permission.READ_CALL_LOG");
        OP_TO_PERMISSION.put("android:write_call_log", "android.permission.WRITE_CALL_LOG");
        OP_TO_PERMISSION.put("android:read_sms", "android.permission.READ_SMS");
        OP_TO_PERMISSION.put("android:send_sms", "android.permission.SEND_SMS");
        OP_TO_PERMISSION.put("android:call_phone", "android.permission.CALL_PHONE");
        OP_TO_PERMISSION.put("android:read_external_storage",
                "android.permission.READ_EXTERNAL_STORAGE");
        OP_TO_PERMISSION.put("android:write_external_storage",
                "android.permission.WRITE_EXTERNAL_STORAGE");
        OP_TO_PERMISSION.put("android:post_notification", "android.permission.POST_NOTIFICATIONS");
    }

    public AppOpsHook() {
        super(NAME);
    }

    @Override
    protected Object getWho() {
        GuestRuntime runtime = GuestRuntime.get();
        if (runtime == null) {
            return null;
        }
        Object appOps = runtime.context().getSystemService(Context.APP_OPS_SERVICE);
        return appOps != null ? QuietReflector.getField(appOps, "mService") : null;
    }

    @Override
    protected void inject(Object base, Object proxy) {
        GuestRuntime runtime = GuestRuntime.get();
        if (runtime == null) {
            return;
        }
        Object appOps = runtime.context().getSystemService(Context.APP_OPS_SERVICE);
        if (appOps == null) {
            return;
        }
        if (!QuietReflector.setField(appOps, "mService", proxy)) {
            Log.w(TAG, NAME + ": cannot replace AppOpsManager.mService");
        }
    }

    /** @return MODE_ALLOWED / MODE_IGNORED when the op maps to a permission, otherwise null. */
    private static Integer decide(String op) {
        String permission = OP_TO_PERMISSION.get(op);
        if (permission == null) {
            return null;
        }
        return GuestPermissionState.isGranted(permission)
                ? AppOpsManager.MODE_ALLOWED
                : AppOpsManager.MODE_IGNORED;
    }

    @Hooks.ProxyMethods({"checkOp", "checkOpNoThrow", "noteOp", "noteOpNoThrow", "startOp"})
    public static final class CheckOp extends MethodHook {

        public CheckOp() {
            super("checkOp");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) throws Throwable {
            String op = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0]
                    : null;
            Integer decision = decide(op);
            if (decision == null) {
                return method.invoke(who, args);
            }
            return decision;
        }
    }

    @Hooks.ProxyMethod("startOpNoThrow")
    public static final class StartOpNoThrow extends MethodHook {

        public StartOpNoThrow() {
            super("startOpNoThrow");
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) throws Throwable {
            String op = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0]
                    : null;
            Integer decision = decide(op);
            if (decision == null) {
                return method.invoke(who, args);
            }
            return decision;
        }
    }
}
