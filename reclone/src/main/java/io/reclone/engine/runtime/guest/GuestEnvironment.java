package io.reclone.engine.runtime.guest;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.res.Resources;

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

    /** Classloader that resolves the guest APK's classes. */
    ClassLoader classLoader();

    /** Resources of the guest APK. */
    Resources resources();

    /** Activity info for a guest activity class, or {@code null} when it is not declared. */
    ActivityInfo activityInfoFor(String className);

    /** Theme applied to guest activities; 0 means "use the guest Application's theme". */
    int themeResource();

    /** Class name of the declared proxy activity living in this guest process. */
    String proxyActivityClassName();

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
