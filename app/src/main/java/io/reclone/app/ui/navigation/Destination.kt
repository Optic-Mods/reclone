package io.reclone.app.ui.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import io.reclone.app.R

/**
 * The four top-level tabs.
 *
 * Icons come from `res/drawable` rather than `material-icons-extended`: the app ships its own
 * vectors, and the extended icon artefact adds several megabytes of classes while the release
 * build still has minification disabled.
 */
enum class ReCloneDestination(
    val route: String,
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int
) {
    Apps("apps", R.string.tab_apps, R.drawable.ic_apps),
    Engine("engine", R.string.tab_engine, R.drawable.ic_engine),
    Debug("debug", R.string.tab_debug, R.drawable.ic_debug),
    Settings("settings", R.string.tab_settings, R.drawable.ic_settings);

    companion object {
        /** Falls back to Apps so a null route (first frame) never renders an empty bar. */
        fun fromRoute(route: String?): ReCloneDestination =
            entries.firstOrNull { it.route == route } ?: Apps
    }
}
