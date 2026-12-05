package io.reclone.engine.hook;

import android.content.ComponentName;
import android.content.Intent;

import java.util.List;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.runtime.guest.GuestEnvironment;
import io.reclone.engine.virtual.PendingActivityPool;
import io.reclone.engine.virtual.VirtualLaunchExtras;

/**
 * Redirects activity starts that stay inside the guest onto a spare proxy activity.
 *
 * <p>This is the fix for the most visible leak in the engine. When the guest starts one of its own
 * activities — an ad SDK opening its fullscreen view, an app opening its settings screen — the
 * intent carries the guest component name, e.g.
 * {@code com.example.app/com.applovin.adview.AppLovinFullscreenActivity}. It goes straight to the
 * real {@code ActivityTaskManager}, which resolves the component against the *installed* package:
 * the start is refused with {@code Permission Denial: ... not exported from uid ...} when that
 * package happens to be installed, and would open the real app otherwise. The guest then dies with
 * a {@code SecurityException} nobody in the guest can catch.
 *
 * <p>Rewriting the component onto a proxy activity keeps the whole flow inside the sandbox: the
 * system sees a start of our own component from our own UID, which it must allow, and
 * {@code GuestInstrumentation} swaps in the real guest class when the launch reaches the process.
 *
 * <p>Intents for <em>other</em> packages are deliberately left alone: opening the system share
 * sheet or a browser is a legitimate external link, and virtualizing it would break it.
 */
public final class ActivityStartInterceptor {

    private static final String TAG = "ReCloneHook";

    /** Original component package, restored before the guest activity runs. */
    public static final String ORIGINAL_PACKAGE =
            "io.reclone.engine.extra.ORIGINAL_COMPONENT_PACKAGE";

    /** Original component class, restored before the guest activity runs. */
    public static final String ORIGINAL_CLASS = "io.reclone.engine.extra.ORIGINAL_COMPONENT_CLASS";

    /** Proxy component standing in for the start, so the pool can be released on destroy. */
    public static final String PROXY_COMPONENT = "io.reclone.engine.extra.PROXY_COMPONENT";

    private ActivityStartInterceptor() {
    }

    /**
     * Rewrites the intent argument of an {@code ActivityTaskManager} / {@code ActivityManager}
     * call, in place.
     *
     * @return {@code true} when the call carried an in-guest start that was redirected
     */
    public static boolean intercept(Object[] args, GuestEnvironment environment) {
        if (args == null || environment == null || !environment.isReady()) {
            return false;
        }
        for (int index = 0; index < args.length; index++) {
            if (!(args[index] instanceof Intent)) {
                continue;
            }
            Intent rewritten = redirect((Intent) args[index], environment);
            if (rewritten != null) {
                args[index] = rewritten;
                return true;
            }
        }
        return false;
    }

    /**
     * @return the intent to hand to the system, or {@code null} when this start must be left alone
     */
    private static Intent redirect(Intent source, GuestEnvironment environment) {
        try {
            ComponentName original = source.getComponent();
            String target = original != null ? original.getPackageName() : source.getPackage();
            if (target == null) {
                return null;
            }
            // A start of our own proxy component is the host's launch (or a permission dialog);
            // there is nothing to redirect.
            if (environment.isProxyComponent(original)) {
                return null;
            }
            if (!target.equals(environment.packageName())) {
                return null;
            }

            String guestClass = original != null ? original.getClassName() : null;
            if (guestClass == null || guestClass.isEmpty()) {
                // Resolved by package only: the app's launch screen is the only safe assumption.
                guestClass = environment.launchActivityClassName();
            }
            if (guestClass == null || guestClass.isEmpty()) {
                Log.w(TAG, "in-guest start without a resolvable activity; leaving it alone");
                return null;
            }

            ComponentName proxy = PendingActivityPool.acquire(
                    environment.slot(), environment.hostPackageName());

            // Copy so the caller's Intent object keeps pointing at its own component: some SDKs
            // reuse the instance and would otherwise re-resolve to the proxy.
            Intent replacement = new Intent(source);
            replacement.putExtra(ORIGINAL_PACKAGE, target);
            replacement.putExtra(ORIGINAL_CLASS, guestClass);
            replacement.putExtra(PROXY_COMPONENT, proxy.getClassName());
            // The package name has to go: with it set, the system resolves the intent against the
            // guest package and rejects the proxy component as not belonging to it.
            replacement.setPackage(null);
            replacement.setComponent(proxy);
            VirtualLaunchExtras.decorate(replacement, environment.packageName(), guestClass,
                    VirtualLaunchExtras.sessionId(source), environment.slot());

            Log.i(TAG, "redirecting in-guest start " + guestClass + " -> " + proxy.getClassName());
            return replacement;
        } catch (Throwable error) {
            // Never let a redirect failure break a start the app expects to work.
            Log.w(TAG, "could not redirect an in-guest start", error);
            return null;
        }
    }

    /** True when the call is one of the activity-start entry points. */
    public static boolean isStartCall(String methodName) {
        return methodName != null && methodName.startsWith("startActivity");
    }

    /** Reads the original component back, so the guest sees the intent it created. */
    public static ComponentName originalComponent(Intent intent) {
        if (intent == null) {
            return null;
        }
        String packageName = intent.getStringExtra(ORIGINAL_PACKAGE);
        String className = intent.getStringExtra(ORIGINAL_CLASS);
        if (packageName == null || className == null) {
            return null;
        }
        return new ComponentName(packageName, className);
    }

    /** Extracts every Intent in an argument list; exposed for tests. */
    public static List<Intent> intents(Object[] args) {
        List<Intent> found = new java.util.ArrayList<>();
        if (args != null) {
            for (Object argument : args) {
                if (argument instanceof Intent) {
                    found.add((Intent) argument);
                }
            }
        }
        return found;
    }
}
