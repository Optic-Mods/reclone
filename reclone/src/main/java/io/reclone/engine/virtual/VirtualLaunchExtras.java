package io.reclone.engine.virtual;

import android.content.Intent;

/**
 * Extras that travel from the host to a guest process on the launch intent.
 *
 * <p>They are the only channel the proxy activity needs: the host knows which virtual package and
 * which activity the user asked for, the guest process knows how to resolve them. Keeping the keys
 * in one place stops the host and the hook layer from drifting apart.
 */
public final class VirtualLaunchExtras {

    /** Virtual package name, e.g. {@code com.example.app}. */
    public static final String GUEST_PACKAGE = "io.reclone.engine.extra.GUEST_PACKAGE";

    /** Fully qualified activity class inside the guest APK. */
    public static final String GUEST_ACTIVITY = "io.reclone.engine.extra.GUEST_ACTIVITY";

    /** Launch session id, used to correlate the launch result and permission round-trips. */
    public static final String SESSION_ID = "io.reclone.engine.extra.SESSION_ID";

    /** Slot (and therefore {@code :guestN} process) the launch was reserved in. */
    public static final String SLOT = "io.reclone.engine.extra.SLOT";

    private VirtualLaunchExtras() {
    }

    /** Writes the guest identity onto an intent. */
    public static Intent decorate(Intent intent, String packageName, String activityClass, int sessionId, int slot) {
        intent.putExtra(GUEST_PACKAGE, packageName);
        intent.putExtra(GUEST_ACTIVITY, activityClass);
        intent.putExtra(SESSION_ID, sessionId);
        intent.putExtra(SLOT, slot);
        return intent;
    }

    public static String guestPackage(Intent intent) {
        return intent != null ? intent.getStringExtra(GUEST_PACKAGE) : null;
    }

    public static String guestActivity(Intent intent) {
        return intent != null ? intent.getStringExtra(GUEST_ACTIVITY) : null;
    }

    public static int sessionId(Intent intent) {
        return intent != null ? intent.getIntExtra(SESSION_ID, 0) : 0;
    }

    public static int slot(Intent intent) {
        return intent != null ? intent.getIntExtra(SLOT, -1) : -1;
    }
}
