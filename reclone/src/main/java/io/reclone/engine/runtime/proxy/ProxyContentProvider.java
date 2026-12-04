package io.reclone.engine.runtime.proxy;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import io.reclone.engine.runtime.guest.GuestRuntime;

/**
 * Declared bootstrap provider, one per slot, living in {@code :guestN}.
 *
 * <p>The platform instantiates a process's providers before any activity, which makes this the
 * earliest point at which our code runs in the guest. It reports whether the runtime is up; the
 * launch payload itself travels on the service intent, so a guest can never be pointed at another
 * package's APK through a later call.
 */
public class ProxyContentProvider extends ContentProvider {

    private static final String TAG = "ReCloneProxy";

    /** Method the host may call to ask whether this process finished bootstrapping. */
    public static final String METHOD_QUERY_BOOTSTRAP = "io.reclone.engine.action.QUERY_BOOTSTRAP";

    @Override
    public boolean onCreate() {
        Log.i(TAG, "guest process provider created");
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (METHOD_QUERY_BOOTSTRAP.equals(method)) {
            Bundle result = new Bundle();
            GuestRuntime runtime = GuestRuntime.get();
            result.putBoolean("bootstrapped", runtime != null && runtime.isReady());
            result.putString("state", runtime != null ? runtime.describe() : "not bootstrapped");
            return result;
        }
        return super.call(method, arg, extras);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
