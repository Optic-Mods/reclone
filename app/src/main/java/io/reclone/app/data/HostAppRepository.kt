package io.reclone.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/** A host app that can be cloned into the virtual environment. */
data class HostAppInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable
)

/** Reads host packages only; the engine resolves and installs them. */
class HostAppRepository(private val context: Context) {
    fun launchableApps(): List<HostAppInfo> {
        val pm = context.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(query, PackageManager.MATCH_ALL)
            .map { resolveInfo ->
                val activity = resolveInfo.activityInfo
                HostAppInfo(
                    packageName = activity.packageName,
                    label = runCatching { activity.loadLabel(pm).toString() }
                        .getOrDefault(activity.packageName),
                    icon = runCatching { activity.loadIcon(pm) }
                        .getOrDefault(context.getDrawable(android.R.drawable.sym_def_app_icon)!!)
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }
}
