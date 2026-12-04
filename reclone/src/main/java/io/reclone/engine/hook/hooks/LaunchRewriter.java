package io.reclone.engine.hook.hooks;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Message;
import android.util.Log;

import java.util.List;

import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestEnvironment;
import io.reclone.engine.virtual.VirtualLaunchExtras;

/**
 * Rewrites a proxy-activity launch into the guest's real activity.
 *
 * <p>Shared by the Java {@link HandlerCallbackHook} and the native
 * {@code NativeActivityThreadFallback}: both paths must produce exactly the same launch, or the
 * behaviour would depend on which one happened to install.
 */
public final class LaunchRewriter {

    private static final String TAG = "ReCloneHook";

    private static final int LAUNCH_ACTIVITY = 100;
    private static final int EXECUTE_TRANSACTION = 159;

    private static final String LAUNCH_ACTIVITY_ITEM =
            "android.app.servertransaction.LaunchActivityItem";

    private LaunchRewriter() {
    }

    /**
     * @return {@code true} when the message was a launch that got rewritten
     */
    public static boolean rewrite(Message message) {
        if (message == null) {
            return false;
        }
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment == null || !environment.isReady()) {
            return false;
        }
        try {
            if (message.what == LAUNCH_ACTIVITY) {
                return rewriteClientRecord(message.obj, environment);
            }
            if (message.what == EXECUTE_TRANSACTION) {
                return rewriteTransaction(message.obj, environment);
            }
        } catch (Throwable error) {
            // A failed rewrite must not eat the message: falling through lets the proxy activity
            // run and report the failure instead of leaving a blank screen.
            Log.w(TAG, "launch rewrite failed", error);
        }
        return false;
    }

    /** Pre-P path: {@code ActivityClientRecord.intent} / {@code .activityInfo}. */
    private static boolean rewriteClientRecord(Object record, GuestEnvironment environment) {
        if (record == null) {
            return false;
        }
        Object intentValue = QuietReflector.getField(record, "intent");
        if (!(intentValue instanceof Intent)) {
            return false;
        }
        Intent replacement = buildGuestIntent((Intent) intentValue, environment);
        if (replacement == null) {
            return false;
        }
        ActivityInfo info = environment.activityInfoFor(replacement.getComponent().getClassName());
        if (info == null) {
            Log.w(TAG, "no ActivityInfo for " + replacement.getComponent());
            return false;
        }
        QuietReflector.setField(record, "intent", replacement);
        QuietReflector.setField(record, "activityInfo", info);
        Log.i(TAG, "launching guest activity " + replacement.getComponent());
        return true;
    }

    /** P+ path: {@code ClientTransaction.mActivityCallbacks -> LaunchActivityItem}. */
    private static boolean rewriteTransaction(Object transaction, GuestEnvironment environment) {
        if (transaction == null) {
            return false;
        }
        Object callbacks = QuietReflector.getField(transaction, "mActivityCallbacks");
        if (!(callbacks instanceof List)) {
            return false;
        }
        boolean rewritten = false;
        for (Object item : (List<?>) callbacks) {
            if (item == null || !LAUNCH_ACTIVITY_ITEM.equals(item.getClass().getName())) {
                continue;
            }
            Object intentValue = io.reclone.engine.hook.QuietReflector.getField(item, "mIntent");
            if (!(intentValue instanceof Intent)) {
                continue;
            }
            Intent replacement = buildGuestIntent((Intent) intentValue, environment);
            if (replacement == null) {
                continue;
            }
            ActivityInfo info =
                    environment.activityInfoFor(replacement.getComponent().getClassName());
            if (info == null) {
                Log.w(TAG, "no ActivityInfo for " + replacement.getComponent());
                continue;
            }
            io.reclone.engine.hook.QuietReflector.setField(item, "mIntent", replacement);
            io.reclone.engine.hook.QuietReflector.setField(item, "mInfo", info);
            Log.i(TAG, "launching guest activity " + replacement.getComponent());
            rewritten = true;
        }
        return rewritten;
    }

    /**
     * @return the guest intent, or {@code null} when this launch is not a proxy launch for this
     *         process (a real host activity, for example).
     */
    private static Intent buildGuestIntent(Intent source, GuestEnvironment environment) {
        ComponentName component = source.getComponent();
        if (!environment.isProxyComponent(component)) {
            return null;
        }
        String activityClass = VirtualLaunchExtras.guestActivity(source);
        if (activityClass == null || activityClass.isEmpty()) {
            // An empty extra means "the app's own launch activity", which only the guest knows.
            activityClass = environment.launchActivityClassName();
        }
        if (activityClass == null || activityClass.isEmpty()) {
            Log.w(TAG, "proxy intent without a guest activity, and the package declares none");
            return null;
        }
        Intent replacement = new Intent(source);
        replacement.setComponent(new ComponentName(environment.packageName(), activityClass));
        return replacement;
    }
}
