package io.reclone.engine.runtime.guest;

import android.content.pm.PackageManager;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The guest's view of permission decisions.
 *
 * <p>Populated from the host: the launch payload carries what is already granted, and every
 * platform result that comes back updates this table. The hooks answer from here, which means a
 * permission the user denied stays denied inside the virtual app instead of being granted by the
 * virtualization layer.
 *
 * <p>Unknown permissions are denied. That is the safe default: an app that was never granted
 * something must not be able to obtain it just because the engine does not know the name.
 */
public final class GuestPermissionState {

    private static final Map<String, Boolean> DECISIONS =
            Collections.synchronizedMap(new HashMap<String, Boolean>());

    private GuestPermissionState() {
    }

    /** Seeds decisions from the host; entries already decided are overwritten. */
    public static void seed(Map<String, Boolean> decisions) {
        if (decisions == null) {
            return;
        }
        DECISIONS.putAll(decisions);
    }

    /** Records a batch of platform results. */
    public static void apply(String[] permissions, int[] grantResults) {
        if (permissions == null || grantResults == null) {
            return;
        }
        for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
            if (permissions[i] != null) {
                DECISIONS.put(permissions[i],
                        grantResults[i] == PackageManager.PERMISSION_GRANTED);
            }
        }
    }

    /** True only when the host granted this permission for the current guest. */
    public static boolean isGranted(String permission) {
        if (permission == null) {
            return false;
        }
        Boolean granted = DECISIONS.get(permission);
        return granted != null && granted;
    }

    /** True when the guest has an explicit decision, granted or denied. */
    public static boolean isKnown(String permission) {
        return permission != null && DECISIONS.containsKey(permission);
    }

    public static int checkResult(String permission) {
        return isGranted(permission)
                ? PackageManager.PERMISSION_GRANTED
                : PackageManager.PERMISSION_DENIED;
    }

    public static void clear() {
        DECISIONS.clear();
    }
}
