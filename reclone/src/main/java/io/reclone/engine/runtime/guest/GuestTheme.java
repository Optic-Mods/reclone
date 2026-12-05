package io.reclone.engine.runtime.guest;

import android.app.Activity;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.QuietReflector;

/**
 * Gives a guest activity the guest's own theme and window decoration.
 *
 * <p>The proxy activity is declared in the manifest with {@code Theme.Translucent.NoTitleBar}: that
 * is the host's theme, and it is what the guest window starts from. Applying the guest style with
 * {@code Activity.setTheme} is not enough to fix that, because {@code ContextThemeWrapper}
 * <em>merges</em> the style onto the theme already in place — anything the guest theme does not
 * define keeps the host value. A Material theme does not define {@code android:statusBarColor}
 * (apps call {@code enableEdgeToEdge} instead), so the host's opaque black status bar survived, and
 * the translucent host window is why the navigation bar showed the platform default over the
 * guest's content.
 *
 * <p>So the theme object is replaced outright: a fresh {@link Resources.Theme} built from the guest
 * resources with only the guest style applied. {@code PhoneWindow} reads its layout and system-bar
 * flags from that object when the decor is created inside the guest's {@code onCreate}, which is
 * exactly when they are supposed to be read.
 *
 * <p>Everything is best-effort: if a field write is refused, the activity keeps the merged theme
 * and still runs.
 */
final class GuestTheme {

    private static final String TAG = "ReCloneGuest";

    private static final int[] WINDOW_ATTRS = {
            android.R.attr.windowDrawsSystemBarBackgrounds,
            android.R.attr.statusBarColor,
            android.R.attr.navigationBarColor,
            android.R.attr.windowLightStatusBar,
            android.R.attr.windowLightNavigationBar,
            android.R.attr.windowFullscreen,
            android.R.attr.windowBackground,
    };

    private GuestTheme() {
    }

    /**
     * Applies the guest theme for {@code guestClass} to the hosting activity.
     *
     * @param guestClass guest activity the proxy is standing in for, may be {@code null}
     */
    static void apply(Activity activity, GuestEnvironment environment, String guestClass) {
        try {
            Resources resources = environment.resources();
            if (resources == null) {
                return;
            }
            int themeResource = themeResourceFor(environment, guestClass);
            if (themeResource == 0) {
                Log.w(TAG, "guest declares no theme; keeping the host theme");
                return;
            }

            Resources.Theme theme = resources.newTheme();
            theme.applyStyle(themeResource, true);

            // Replace the theme rather than stacking onto it: this is what removes the host's
            // black status bar, its translucent window and any action bar it contributed.
            QuietReflector.setField(activity, "mThemeResource", themeResource);
            if (!QuietReflector.setField(activity, "mTheme", theme)) {
                Log.w(TAG, "cannot replace Activity.mTheme; relying on the merged theme");
            }

            applyWindowAttributes(activity, theme);
        } catch (Throwable error) {
            Log.w(TAG, "cannot apply the guest theme", error);
        }
    }

    /** Activity-level theme when the APK declares one, else the application theme. */
    private static int themeResourceFor(GuestEnvironment environment, String guestClass) {
        android.content.pm.ActivityInfo info = environment.activityInfoFor(guestClass);
        if (info != null && info.theme != 0) {
            return info.theme;
        }
        return environment.themeResource();
    }

    /**
     * Mirrors the system-bar settings the guest theme defines onto the window.
     *
     * <p>Only attributes the theme actually declares are written. An undeclared
     * {@code statusBarColor} must stay undeclared so the platform's own default for that theme
     * applies — guessing a colour here is how a themed app ends up with an invisible status bar.
     */
    private static void applyWindowAttributes(Activity activity, Resources.Theme theme) {
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        TypedArray attributes = null;
        try {
            attributes = theme.obtainStyledAttributes(WINDOW_ATTRS);

            if (attributes.hasValue(0)) {
                boolean draws = attributes.getBoolean(0, false);
                if (draws) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                }
            }
            if (attributes.hasValue(1)) {
                window.setStatusBarColor(attributes.getColor(1, 0));
            }
            if (attributes.hasValue(2)) {
                window.setNavigationBarColor(attributes.getColor(2, 0));
            }
            if (attributes.hasValue(5) && attributes.getBoolean(5, false)) {
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }

            int visibility = 0;
            if (attributes.hasValue(3) && attributes.getBoolean(3, false)) {
                visibility |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (attributes.hasValue(4) && attributes.getBoolean(4, false)) {
                visibility |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            if (visibility != 0) {
                View decor = window.getDecorView();
                decor.setSystemUiVisibility(decor.getSystemUiVisibility() | visibility);
            }

            if (attributes.hasValue(6)) {
                Drawable background = attributes.getDrawable(6);
                if (background != null) {
                    // Draws the guest's own background while the app inflates, instead of the
                    // host's transparent window over a black surface.
                    window.setBackgroundDrawable(background);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot mirror the guest window attributes", error);
        } finally {
            if (attributes != null) {
                attributes.recycle();
            }
        }
    }
}
