package io.reclone.engine.permission;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import io.reclone.engine.api.PermissionState;
import io.reclone.engine.api.VirtualAppInfo;
import io.reclone.engine.api.VirtualPermission;

/**
 * Decides what a virtual app may use, without ever bypassing Android's security model.
 *
 * The host process is the only one that can show a permission dialog and the only one whose
 * grants are real, so a guest permission is granted only when both conditions hold:
 *   1. the host app itself holds the permission (`Context.checkSelfPermission`), and
 *   2. the user granted it to this virtual app (recorded in {@link PermissionStore}).
 *
 * Anything else is DENIED or ASK. This is a deliberate divergence from reference engines that
 * auto-grant permission checks inside the guest: doing that would let a cloned app use a
 * capability the user never approved.
 */
public final class PermissionManager {

    private static final String TAG = "ReClonePermissions";

    private final Context context;
    private final PermissionStore store;

    public PermissionManager(Context context, PermissionStore store) {
        this.context = context.getApplicationContext();
        this.store = store;
    }

    /** Declared permissions of a virtual app with their effective state. */
    public List<VirtualPermission> describe(VirtualAppInfo app) {
        List<VirtualPermission> result = new ArrayList<>();
        for (String permission : app.getRequestedPermissions()) {
            result.add(new VirtualPermission(permission, stateFor(app.getPackageName(),
                    app.getUserId(), permission)));
        }
        return result;
    }

    /** Effective state of one permission for one virtual app. */
    public PermissionState stateFor(String packageName, int userId, String permission) {
        if (permission == null || permission.isEmpty()) {
            return PermissionState.DENIED;
        }
        PermissionState stored = store.state(packageName, userId, permission);
        if (stored == PermissionState.DENIED) {
            // A recorded denial is final until the user changes it or the app is reset.
            return PermissionState.DENIED;
        }
        if (!hostHolds(permission)) {
            // The host cannot delegate what it does not have; asking would only fail.
            return PermissionState.DENIED;
        }
        return stored;
    }

    /** Guest-facing check: true only for a permission the host can really exercise. */
    public boolean isGuestGranted(String packageName, int userId, String permission) {
        return stateFor(packageName, userId, permission) == PermissionState.GRANTED;
    }

    /** True when the host app itself holds [permission]. */
    public boolean hostHolds(String permission) {
        try {
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable error) {
            Log.w(TAG, "checkSelfPermission failed for " + permission, error);
            return false;
        }
    }

    /** Permissions the host still has to request before the guest can be granted them. */
    public List<String> hostMissing(String[] permissions) {
        Set<String> missing = new LinkedHashSet<>();
        if (permissions == null) {
            return new ArrayList<>(missing);
        }
        for (String permission : permissions) {
            if (permission != null && !permission.isEmpty() && !hostHolds(permission)) {
                missing.add(permission);
            }
        }
        return new ArrayList<>(missing);
    }

    /**
     * Records the outcome of the platform dialog.
     *
     * A grant is only persisted when the platform reported GRANTED for the host; a denial is
     * persisted as DENIED so the guest sees the same answer on every later check.
     */
    public void recordResult(String packageName, int userId, String[] permissions,
                             int[] grantResults) {
        if (permissions == null || grantResults == null) {
            return;
        }
        int count = Math.min(permissions.length, grantResults.length);
        for (int i = 0; i < count; i++) {
            String permission = permissions[i];
            if (permission == null || permission.isEmpty()) {
                continue;
            }
            boolean granted = grantResults[i] == PackageManager.PERMISSION_GRANTED
                    && hostHolds(permission);
            store.set(packageName, userId, permission,
                    granted ? PermissionState.GRANTED : PermissionState.DENIED);
        }
    }

    /**
     * Marks permissions the guest asked for but the user has not decided yet as ASK, so the
     * dialog can be shown for them. Returns the permissions that still need a decision.
     */
    public List<String> markPending(String packageName, int userId, String[] permissions) {
        List<String> pending = new ArrayList<>();
        if (permissions == null) {
            return pending;
        }
        for (String permission : permissions) {
            if (permission == null || permission.isEmpty()) {
                continue;
            }
            PermissionState state = store.state(packageName, userId, permission);
            if (state != PermissionState.DENIED) {
                pending.add(permission);
            }
        }
        return pending;
    }

    /** True for permissions the platform treats as runtime (dangerous) permissions. */
    public boolean isRuntimePermission(String permission) {
        try {
            PermissionInfo info = context.getPackageManager().getPermissionInfo(permission, 0);
            int base = info.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
            return base == PermissionInfo.PROTECTION_DANGEROUS;
        } catch (Throwable error) {
            return false;
        }
    }

    /**
     * Permissions the virtual app declared that the host also declares.
     *
     * A virtual app cannot use a permission the host never declared: the platform would reject
     * the request, so such permissions are refused up front instead of showing a dialog that
     * can only fail.
     */
    public List<String> declaredByHost(String[] permissions) {
        List<String> result = new ArrayList<>();
        if (permissions == null) {
            return result;
        }
        Set<String> hostDeclared = hostDeclaredPermissions();
        for (String permission : permissions) {
            if (permission != null && hostDeclared.contains(permission)) {
                result.add(permission);
            }
        }
        return result;
    }

    public void reset(String packageName, int userId) {
        store.remove(packageName, userId);
    }

    private Set<String> hostDeclaredPermissions() {
        Set<String> declared = new LinkedHashSet<>();
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS);
            if (info.requestedPermissions != null) {
                for (String permission : info.requestedPermissions) {
                    declared.add(permission);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "could not read host permissions", error);
        }
        return declared;
    }
}
