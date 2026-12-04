package io.reclone.engine.hook.hooks;

import android.util.Log;

import io.reclone.engine.hook.IHook;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.runtime.guest.GuestEnvironment;

/**
 * Points the process's {@code LoadedApk} at the guest APK.
 *
 * <p>{@code LoadedApk} is what the framework consults for the application's classloader, package
 * name and data directories. Without this the guest class would be looked up in the host APK and
 * the guest's {@code Application} would never be created.
 *
 * <p>{@code mSecurityViolation} is cleared because the framework sets it when the APK's code path
 * does not match the package it is running as, which is exactly the case for a virtual package.
 */
public final class ContextHook implements IHook {

    public static final String NAME = "context";

    private static final String TAG = "ReCloneHook";

    private Object mLoadedApk;
    private Object mPreviousClassLoader;
    private volatile boolean mInstalled;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int minimumApiLevel() {
        return 28;
    }

    @Override
    public boolean isInstalled() {
        return mInstalled;
    }

    @Override
    public boolean install() {
        if (mInstalled) {
            return true;
        }
        GuestEnvironment environment = GuestEnvironment.Holder.get();
        if (environment == null || !environment.isReady()) {
            Log.w(TAG, NAME + ": guest environment is not ready");
            return false;
        }
        try {
            Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
            if (activityThreadClass == null) {
                return false;
            }
            Object activityThread = QuietReflector.callStatic(activityThreadClass,
                    "currentActivityThread");
            if (activityThread == null) {
                return false;
            }
            Object boundApplication = QuietReflector.getField(activityThread, "mBoundApplication");
            Object loadedApk = boundApplication != null
                    ? QuietReflector.getField(boundApplication, "info")
                    : null;
            if (loadedApk == null) {
                Log.w(TAG, NAME + ": no LoadedApk on this release");
                return false;
            }

            mPreviousClassLoader = QuietReflector.getField(loadedApk, "mClassLoader");
            boolean applied = QuietReflector.setField(loadedApk, "mClassLoader",
                    environment.classLoader());
            // Not fatal: an APK whose code path differs from its package is exactly what a virtual
            // app looks like, so the framework's own check must not block it.
            QuietReflector.setField(loadedApk, "mSecurityViolation", Boolean.FALSE);

            if (!applied) {
                Log.w(TAG, NAME + ": cannot replace mClassLoader");
                return false;
            }
            mLoadedApk = loadedApk;
            mInstalled = true;
            Log.i(TAG, NAME + ": guest classloader installed");
            return true;
        } catch (Throwable error) {
            Log.w(TAG, NAME + ": install failed", error);
            return false;
        }
    }

    @Override
    public void uninstall() {
        if (mLoadedApk != null && mPreviousClassLoader != null) {
            QuietReflector.setField(mLoadedApk, "mClassLoader", mPreviousClassLoader);
        }
        mInstalled = false;
    }
}
