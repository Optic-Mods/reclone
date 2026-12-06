package io.reclone.engine.runtime.guest;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.res.Resources;
import io.reclone.engine.install.GuestManifest;

/**
 * The guest state the hooks are allowed to see.
 *
 * <p>Hooks live in {@code io.reclone.engine.hook.hooks} and must not depend on the concrete
 * runtime implementation, otherwise a hook cannot be unit-tested and a change in the runtime would
 * ripple through every interceptor. They talk to this interface instead, and
 * {@link Holder} carries the per-process instance.
 */
public interface GuestEnvironment {

    /** True once the guest classloader, resources and activity table are usable. */
    boolean isReady();

    /** Virtual package name the guest presents to itself. */
    String packageName();

    /**
     * Package that actually owns the process (and therefore its UID).
     *
     * <p>System services validate caller package names against the real UID, so hooks that pass a
     * guest package to them must replace it with this value.
     */
    String hostPackageName();

    /** Classloader that resolves the guest APK's classes. */
    ClassLoader classLoader();

    /** Resources of the guest APK. */
    Resources resources();

    /** Activity info for a guest activity class, or {@code null} when it is not declared. */
    ActivityInfo activityInfoFor(String className);

    /**
     * The guest APK's own manifest, or {@code null} when it could not be read. Hooks use it to fill
     * the fields the platform's archive parser drops.
     */
    default GuestManifest manifest() {
        return null;
    }

    /**
     * Activity a bare launch resolves to, or {@code null} when the package declares none.
     *
     * <p>The host sends an empty activity when the user just tapped the app, so the rewrite needs
     * an authoritative answer here: the APK's manifest intent filters are not readable through
     * {@code getPackageArchiveInfo}, and guessing from the class name would open the wrong screen.
     */
    String launchActivityClassName();

    /** Theme applied to guest activities; 0 means "use the guest Application's theme". */
    int themeResource();

    /** Class name of the declared proxy activity living in this guest process. */
    String proxyActivityClassName();

    /**
     * Guest slot this process was reserved for (the {@code :guestN} index).
     *
     * <p>Needed to pick the right pool of spare proxy activities: they are declared per slot.
     */
    int slot();

    /**
     * The guest {@code Context} handed to activities and the guest {@code Application}.
     *
     * <p>It reports the guest package, resources and data dirs, while every system-facing call
     * ({@code getContentResolver}, {@code getOpPackageName}, {@code getAttributionSource}) delegates
     * to the host base context, which is the identity the system can actually validate.
     */
    android.content.Context guestContext();

    /**
     * The guest {@code Application} instance, or {@code null} before it is created.
     *
     * <p>Guest code reaches the application through several doors that all have to agree:
     * {@code getApplicationContext()}, {@code Activity.getApplication()} and
     * {@code ActivityThread.currentApplication()}. Each one is fed from this single instance.
     */
    android.app.Application guestApplication();

    /** True when the component is this process's proxy component. */
    boolean isProxyComponent(ComponentName component);

    /**
     * Per-process holder.
     *
     * <p>A guest process hosts exactly one virtual package, so a single slot is correct here and
     * keeps the hooks free of static configuration plumbing.
     */
    final class Holder {

        private static volatile GuestEnvironment sInstance;

        private Holder() {
        }

        public static GuestEnvironment get() {
            return sInstance;
        }

        public static void set(GuestEnvironment environment) {
            sInstance = environment;
        }

        public static void clear() {
            sInstance = null;
        }

        /** Convenience: true only when an environment exists and finished bootstrapping. */
        public static boolean isReady() {
            GuestEnvironment environment = sInstance;
            return environment != null && environment.isReady();
        }
    }
}
