package io.reclone.engine.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.reclone.engine.R;
import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.launch.LaunchCoordinator;
import io.reclone.engine.runtime.EngineHostBridge;
import io.reclone.engine.virtual.VirtualComponentCatalog;
import io.reclone.engine.virtual.VirtualLaunchExtras;

/**
 * Native launch screen for a virtual application.
 *
 * <p>Shows the app's icon centred with its name underneath and an indeterminate ring around the
 * icon while the guest runtime is prepared and its process spawned. As soon as the process is up,
 * the proxy activity of that slot is started; the {@code ActivityThread} hook turns it into the
 * guest's real activity, and this screen fades out. The user therefore sees one continuous
 * transition instead of a frozen launcher.
 *
 * <p>The screen is pure framework UI on purpose: a virtual app cannot break it by shipping a
 * broken theme, and it stays responsive because nothing heavy runs on the main thread.
 */
public class LaunchActivity extends Activity {

    private static final String TAG = "ReCloneLaunch";

    /** Virtual package to launch. */
    public static final String EXTRA_PACKAGE_NAME = "io.reclone.engine.extra.LAUNCH_PACKAGE";
    /** Virtual user id. */
    public static final String EXTRA_USER_ID = "io.reclone.engine.extra.LAUNCH_USER";
    /** Label shown under the icon; the caller resolves it so this screen needs no engine state. */
    public static final String EXTRA_LABEL = "io.reclone.engine.extra.LAUNCH_LABEL";
    /** APK of the installed virtual copy, used to render the icon. */
    public static final String EXTRA_APK_PATH = "io.reclone.engine.extra.LAUNCH_APK";
    /** Fully qualified guest activity; empty means "the app's launch activity". */
    public static final String EXTRA_ACTIVITY = "io.reclone.engine.extra.LAUNCH_ACTIVITY";

    private static final long LAUNCH_TIMEOUT_MS = 25_000L;

    /** Bounded wait for the guest runtime; the launch timeout still owns the user-visible error. */
    private static final long RUNTIME_READY_TIMEOUT_MS = 15_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean finished = new AtomicBoolean(false);

    private ImageView iconView;
    private TextView nameView;
    private TextView statusView;
    private CircularProgressView progressView;
    private View errorPanel;
    private TextView errorView;

    private String packageName;
    private int userId;
    private String label;
    private String apkPath;
    private String activityClass;

    private final Runnable timeout = () -> fail("The app took too long to start");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launch);

        iconView = findViewById(R.id.launch_icon);
        nameView = findViewById(R.id.launch_name);
        statusView = findViewById(R.id.launch_status);
        progressView = findViewById(R.id.launch_progress);
        errorPanel = findViewById(R.id.launch_error_panel);
        errorView = findViewById(R.id.launch_error);

        Button retry = findViewById(R.id.launch_retry);
        Button close = findViewById(R.id.launch_close);
        retry.setOnClickListener(view -> {
            hideError();
            startLaunch();
        });
        close.setOnClickListener(view -> finish());

        Intent intent = getIntent();
        packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME);
        userId = intent.getIntExtra(EXTRA_USER_ID, 0);
        label = intent.getStringExtra(EXTRA_LABEL);
        apkPath = intent.getStringExtra(EXTRA_APK_PATH);
        activityClass = intent.getStringExtra(EXTRA_ACTIVITY);

        if (packageName == null || packageName.isEmpty()) {
            fail("No application was requested");
            return;
        }
        nameView.setText(label != null && !label.isEmpty() ? label : packageName);
        iconView.setImageDrawable(loadIcon());
        startLaunch();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(timeout);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void startLaunch() {
        mainHandler.postDelayed(timeout, LAUNCH_TIMEOUT_MS);
        setBusy(true);
        executor.execute(() -> {
            try {
                LaunchCoordinator coordinator = EngineHostBridge.INSTANCE.getLaunches();
                if (coordinator == null) {
                    post(() -> fail("The engine is not running"));
                    return;
                }
                coordinator.prepare(packageName, userId);
                // Opening the proxy before the guest runtime is up loses a race inside the guest:
                // the rewrite is a no-op until bootstrap finishes and the slot is not registered
                // yet, so the activity either cannot start or finishes instantly.
                if (!coordinator.awaitRuntimeReady(
                        packageName, userId, RUNTIME_READY_TIMEOUT_MS)) {
                    Log.w(TAG, "guest runtime not ready for " + packageName + "; opening anyway");
                }
                post(this::openGuestActivity);
            } catch (Throwable error) {
                Log.w(TAG, "launch failed for " + packageName, error);
                String message = error.getMessage();
                post(() -> fail(message != null ? message : "The app could not be started"));
            }
        });
    }

    /**
     * Starts the proxy activity of the reserved slot. The component genuinely lives in
     * {@code :guestN}, so the system forks that process; the launch hook then swaps in the guest
     * activity before it is instantiated.
     */
    private void openGuestActivity() {
        if (finished.get()) {
            return;
        }
        int slot = findSlotForPackage();
        if (slot < 0) {
            fail("No virtual process slot is available");
            return;
        }
        ComponentName proxy = new ComponentName(getPackageName(),
                VirtualComponentCatalog.INSTANCE.activityClassName(slot));

        Intent guest = new Intent();
        guest.setComponent(proxy);
        VirtualLaunchExtras.decorate(guest, packageName,
                activityClass != null ? activityClass : "", 0, slot);
        guest.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        mainHandler.removeCallbacks(timeout);
        try {
            startActivity(guest);
        } catch (Throwable error) {
            // An undeclared proxy component — the generated manifest not reaching the APK — throws
            // ActivityNotFoundException here, on the main thread. Uncaught, that took the launch
            // screen down instead of telling the user what was wrong.
            Log.e(TAG, "could not start the proxy activity " + proxy, error);
            fail("The virtual activity could not be started: " + error);
            return;
        }
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finished.set(true);
        finish();
    }

    private int findSlotForPackage() {
        LaunchCoordinator coordinator = EngineHostBridge.INSTANCE.getLaunches();
        if (coordinator == null) {
            return -1;
        }
        for (io.reclone.engine.api.RunningProcessInfo process : coordinator.processes()) {
            if (packageName.equals(process.getPackageName()) && process.getUserId() == userId) {
                return process.getSlot();
            }
        }
        return -1;
    }

    private Drawable loadIcon() {
        try {
            if (apkPath != null) {
                PackageManager manager = getPackageManager();
                // GET_META_DATA is required for apps whose icon is an adaptive icon or points at
                // another component; without it loadIcon() falls back to the generic system icon.
                android.content.pm.PackageInfo archive =
                        manager.getPackageArchiveInfo(apkPath, PackageManager.GET_META_DATA);
                ApplicationInfo info = archive != null ? archive.applicationInfo : null;
                if (info != null) {
                    // Both paths must point at the archive, or the resource lookup resolves
                    // against ReClone's own resources and returns the wrong drawable.
                    info.sourceDir = apkPath;
                    info.publicSourceDir = apkPath;
                    Drawable icon = info.loadIcon(manager);
                    if (icon != null) {
                        return icon;
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot load the virtual app icon", error);
        }
        return getDrawable(android.R.drawable.sym_def_app_icon);
    }

    private void setBusy(boolean busy) {
        progressView.setVisibility(busy ? View.VISIBLE : View.GONE);
        statusView.setText(busy ? R.string.launch_preparing : R.string.launch_starting);
    }

    private void fail(String message) {
        if (finished.get()) {
            return;
        }
        finished.set(true);
        mainHandler.removeCallbacks(timeout);
        progressView.setVisibility(View.GONE);
        statusView.setText("");
        errorPanel.setVisibility(View.VISIBLE);
        errorView.setText(message);
    }

    private void hideError() {
        finished.set(false);
        errorPanel.setVisibility(View.GONE);
    }

    private void post(Runnable runnable) {
        mainHandler.post(runnable);
    }
}
