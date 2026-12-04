package io.reclone.engine.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import io.reclone.engine.R;
import io.reclone.engine.runtime.EngineHostBridge;
import io.reclone.engine.runtime.GuestPermissionBridge;

/**
 * Host-side permission UI.
 *
 * <p>A virtual app cannot show a runtime-permission dialog itself: the dialog belongs to the
 * package that owns the process, and the guest shares the host's uid. This activity is that owner.
 * It receives the guest's requested permissions, asks the platform for the ones the host has not
 * been granted yet, and returns the decision to the waiting guest process by session token.
 *
 * <p>Permissions the host manifest never declared, and permissions the user already denied, are
 * reported as denied. Nothing is granted on the guest's behalf.
 */
public class PermissionActivity extends Activity {

    private static final String TAG = "ReClonePermission";

    public static final String EXTRA_PACKAGE_NAME = "io.reclone.engine.extra.PERM_PACKAGE";
    public static final String EXTRA_PERMISSIONS = "io.reclone.engine.extra.PERM_LIST";
    public static final String EXTRA_SESSION_ID = "io.reclone.engine.extra.PERM_SESSION";
    public static final String EXTRA_REQUEST_ID = "io.reclone.engine.extra.PERM_REQUEST";
    public static final String EXTRA_USER_ID = "io.reclone.engine.extra.PERM_USER";

    private static final int REQUEST_CODE = 0x5243;

    private String guestPackage;
    private String[] requested;
    private int sessionId;
    private int requestId;
    private int userId;

    /** Permissions still to ask the platform for; requested once the activity is resumed. */
    private String[] missingHostPermissions;
    private boolean requestPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent intent = getIntent();
        guestPackage = intent.getStringExtra(EXTRA_PACKAGE_NAME);
        requested = intent.getStringArrayExtra(EXTRA_PERMISSIONS);
        sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0);
        requestId = intent.getIntExtra(EXTRA_REQUEST_ID, 0);
        userId = intent.getIntExtra(EXTRA_USER_ID, 0);

        if (requested == null || requested.length == 0) {
            finishWithResult(new String[0], new int[0]);
            return;
        }

        List<String> missing = new ArrayList<>();
        for (String permission : requested) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                missing.add(permission);
            }
        }

        if (missing.isEmpty()) {
            // The host already holds every permission; no dialog is needed.
            int[] granted = new int[requested.length];
            for (int i = 0; i < granted.length; i++) {
                granted[i] = PackageManager.PERMISSION_GRANTED;
            }
            finishWithResult(requested, granted);
            return;
        }

        // requestPermissions() must not run from onCreate: the activity is not resumed yet and
        // the platform can drop the request, leaving the guest waiting forever.
        missingHostPermissions = missing.toArray(new String[0]);
        requestPending = true;
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        if (!requestPending) {
            return;
        }
        requestPending = false;
        String[] toRequest = missingHostPermissions;
        missingHostPermissions = null;
        if (toRequest == null || toRequest.length == 0) {
            finishWithResult(requested, new int[requested.length]);
            return;
        }
        requestPermissions(toRequest, REQUEST_CODE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CODE) {
            return;
        }

        // Re-check every requested permission: the dialog only covered the missing ones, and the
        // guest must receive one result per permission it asked for, in its own order.
        int[] results = new int[requested.length];
        for (int i = 0; i < requested.length; i++) {
            results[i] = checkSelfPermission(requested[i]) == PackageManager.PERMISSION_GRANTED
                    ? PackageManager.PERMISSION_GRANTED
                    : PackageManager.PERMISSION_DENIED;
        }
        finishWithResult(requested, results);
    }

    private void finishWithResult(String[] permissions, int[] grantResults) {
        io.reclone.engine.runtime.GuestPermissionCoordinator coordinator =
                EngineHostBridge.INSTANCE.getPermissions();
        if (coordinator == null) {
            Log.w(TAG, "no permission coordinator; guest " + guestPackage + " gets a denial");
        } else {
            coordinator.deliver(sessionId, requestId, permissions, grantResults);
        }
        finish();
    }
}
