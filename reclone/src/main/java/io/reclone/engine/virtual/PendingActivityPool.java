package io.reclone.engine.virtual;

import android.content.ComponentName;

import java.util.LinkedHashSet;
import java.util.Set;

import io.reclone.engine.diagnostics.Log;

/**
 * Hands out the spare proxy activities a guest's own {@code startActivity} calls are redirected
 * onto.
 *
 * <p>The pool is per process, which is correct here: a guest process hosts exactly one virtual
 * package (one slot), so its spare activities all belong to that slot.
 *
 * <p>Exhaustion is a normal condition, not an error: an app can legitimately open more nested
 * screens than there are spares (deep ad funnels do). Falling back to index 0 keeps the screen
 * inside the guest — the framework supports several instances of one activity class, each with its
 * own token — whereas failing the start would either crash the guest or, if the intent were left
 * untouched, open the real installed app.
 */
public final class PendingActivityPool {

    private static final String TAG = "ReClonePool";

    private static final Set<String> sInUse = new LinkedHashSet<>();

    private PendingActivityPool() {
    }

    /**
     * Reserves a spare proxy activity for a redirect.
     *
     * @param slot    guest slot whose proxies to use
     * @param hostPackage package that owns the proxies (the host application id)
     * @return the component to start, never {@code null}
     */
    public static ComponentName acquire(int slot, String hostPackage) {
        int count = VirtualComponentCatalog.INSTANCE.getPendingActivityCount();
        if (count <= 0) {
            // Nothing generated: fall back to the slot's primary proxy rather than giving up.
            String primary = VirtualComponentCatalog.INSTANCE.activityClassName(slot);
            return new ComponentName(hostPackage, primary);
        }
        synchronized (sInUse) {
            for (int index = 0; index < count; index++) {
                String className = VirtualComponentCatalog.INSTANCE.pendingActivityClassName(slot, index);
                if (!sInUse.contains(className)) {
                    sInUse.add(className);
                    return new ComponentName(hostPackage, className);
                }
            }
            // Every spare is busy. Reuse the first one and say so: the redirect still works, but
            // two running screens share a component name, which only affects diagnostics.
            String className = VirtualComponentCatalog.INSTANCE.pendingActivityClassName(slot, 0);
            Log.w(TAG, "pending activities exhausted (" + count + "); reusing " + className);
            return new ComponentName(hostPackage, className);
        }
    }

    /** Frees the spare backing a finished activity. Unknown names are ignored. */
    public static void release(String className) {
        if (className == null) {
            return;
        }
        synchronized (sInUse) {
            sInUse.remove(className);
        }
    }

    /** Number of spares currently reserved, for the startup log. */
    public static int inUse() {
        synchronized (sInUse) {
            return sInUse.size();
        }
    }

    /** Releases everything; used when a guest process resets. */
    public static void releaseAll() {
        synchronized (sInUse) {
            sInUse.clear();
        }
    }
}
