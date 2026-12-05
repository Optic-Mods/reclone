package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.reclone.engine.diagnostics.Log;

/**
 * Answers {@code Activity.requestPermissions} inside the guest.
 *
 * <p>Without this the request left the process as an ordinary activity start of
 * {@code com.android.permissioncontroller/...GrantPermissionsActivity}. That component belongs to
 * another UID, so the platform refused the start twice over: the guest either crashed with
 * {@code Permission Denial: ... not exported from uid ...} or silently never got a callback, which
 * is why the app appeared to ignore the permission it had just asked for. Even when the dialog did
 * appear, it granted <em>host</em> permissions, which say nothing about the virtual app.
 *
 * <p>The request is therefore consumed here: the permission names go to the host, which owns the
 * decision and persists it, and the answer comes back through
 * {@code IGuestProcess.onPermissionResult}. {@link #deliver} then updates
 * {@link GuestPermissionState} — so every later {@code checkSelfPermission} agrees — and invokes
 * {@code onRequestPermissionsResult} on the activity that asked, so the app's own callback runs.
 *
 * <p>Everything here is best-effort. A request that cannot be forwarded is left to the platform
 * (the caller returns {@code null}), because a broken permission flow must never break the app's
 * launch path.
 */
public final class GuestPermissionRequests {

    private static final String TAG = "ReCloneGuest";

    /** Intent action {@code Activity.requestPermissions} sends to the system. */
    public static final String ACTION_REQUEST_PERMISSIONS =
            "android.content.pm.action.REQUEST_PERMISSIONS";

    /** String array extra carrying the permission names. */
    public static final String EXTRA_PERMISSIONS =
            "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";

    /** Where a forwarded request goes; installed by the guest process service. */
    public interface Sink {
        void request(int requestId, String[] permissions);
    }

    /** A request the guest is waiting on, kept until the host answers. */
    private static final class Pending {
        final WeakReference<Activity> activity;
        final int requestCode;
        final String[] permissions;

        Pending(Activity activity, int requestCode, String[] permissions) {
            this.activity = activity != null ? new WeakReference<>(activity) : null;
            this.requestCode = requestCode;
            this.permissions = permissions;
        }

        Activity activity() {
            return activity != null ? activity.get() : null;
        }
    }

    private static final Map<Integer, Pending> PENDING = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_REQUEST_ID = new AtomicInteger(1);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile Sink sSink;

    private GuestPermissionRequests() {
    }

    /** Installs the channel to the host. Called once, from the guest process service. */
    public static void setSink(Sink sink) {
        sSink = sink;
    }

    /**
     * Consumes a permission-request activity start.
     *
     * @return {@code 0} when the start was handled and must not reach the system; {@code null}
     *         when this is an ordinary start and the caller must proceed normally
     */
    public static Integer tryHandle(Object[] args) {
        Sink sink = sSink;
        if (sink == null || args == null) {
            return null;
        }
        try {
            for (int index = 0; index < args.length; index++) {
                if (!(args[index] instanceof Intent)) {
                    continue;
                }
                Intent intent = (Intent) args[index];
                if (!ACTION_REQUEST_PERMISSIONS.equals(intent.getAction())) {
                    continue;
                }
                String[] permissions = intent.getStringArrayExtra(EXTRA_PERMISSIONS);
                if (permissions == null || permissions.length == 0) {
                    return null;
                }
                int requestId = NEXT_REQUEST_ID.getAndIncrement();
                PENDING.put(requestId, new Pending(GuestInstrumentation.currentActivity(),
                        requestCodeIn(args), permissions));
                try {
                    sink.request(requestId, permissions);
                } catch (Throwable error) {
                    PENDING.remove(requestId);
                    Log.w(TAG, "cannot forward a permission request", error);
                    return null;
                }
                Log.i(TAG, "permission request " + requestId + " forwarded to the host ("
                        + permissions.length + " permission(s))");
                // startActivity() reports 0 on success; the dialog is shown by the host instead.
                return 0;
            }
        } catch (Throwable error) {
            Log.w(TAG, "could not inspect an activity start", error);
        }
        return null;
    }

    /**
     * Delivers the host's decision to the activity that asked.
     *
     * <p>Runs on the main thread: the callback is delivered to app code, which is written to
     * expect it there.
     */
    public static void deliver(int requestId, String[] permissions, int[] grantResults) {
        // Every later check inside the guest must agree with this answer.
        GuestPermissionState.apply(permissions, grantResults);

        Pending pending = PENDING.remove(requestId);
        if (pending == null) {
            Log.w(TAG, "permission result for unknown request " + requestId);
            return;
        }
        final Activity activity = pending.activity();
        if (activity == null) {
            // The app was destroyed while the dialog was up; the decision is still recorded above.
            Log.w(TAG, "permission result " + requestId + " arrived after its activity was gone");
            return;
        }
        final String[] names = permissions != null && permissions.length > 0
                ? permissions
                : pending.permissions;
        final int[] results = grantResults != null
                ? grantResults
                : new int[names.length];
        final int requestCode = pending.requestCode;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    activity.onRequestPermissionsResult(requestCode, names, results);
                } catch (Throwable error) {
                    Log.w(TAG, "guest activity rejected its permission result", error);
                }
            }
        });
    }

    /** Drops every pending request; called when the guest runtime shuts down. */
    public static void clear() {
        PENDING.clear();
        sSink = null;
    }

    /**
     * Recovers the app's {@code requestCode} from the service call's argument list.
     *
     * <p>The request code is not an intent extra: {@code Activity.requestPermissions} passes it
     * positionally, and the system echoes it back in the callback. In every
     * {@code startActivity} signature it is the int that directly follows the {@code resultWho}
     * string, which is what this looks for. Getting it wrong would make the app's
     * {@code switch (requestCode)} miss, so a miss here falls back to 0 rather than guessing.
     */
    private static int requestCodeIn(Object[] args) {
        for (int index = 0; index + 1 < args.length; index++) {
            if (args[index] instanceof String && args[index + 1] instanceof Integer) {
                int candidate = (Integer) args[index + 1];
                if (candidate >= 0 && candidate <= 0xFFFF) {
                    return candidate;
                }
            }
        }
        return 0;
    }
}
