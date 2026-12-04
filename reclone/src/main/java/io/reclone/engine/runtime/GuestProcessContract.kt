package io.reclone.engine.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.reclone.engine.launch.LaunchSpec
import io.reclone.engine.virtual.VirtualComponentCatalog

/**
 * Wire format between the host and a freshly forked guest process.
 *
 * The launch payload travels in the service intent because the system delivers it to the
 * correct process before any code of ours runs: no host round-trip is needed to discover the
 * APK path, and a guest can never be tricked into loading another app's APK by a later call.
 */
object GuestProcessContract {
    // Must match GuestProcessService.EXTRA_SLOT_ID: the service reads this key when the process
    // starts, so a different value here silently leaves every guest process unregistered.
    const val EXTRA_SLOT_INDEX = "io.reclone.engine.extra.SLOT_ID"
    const val EXTRA_SESSION_ID = "io.reclone.engine.extra.SESSION_ID"
    const val EXTRA_PACKAGE_NAME = "io.reclone.engine.extra.PACKAGE_NAME"
    const val EXTRA_USER_ID = "io.reclone.engine.extra.USER_ID"
    const val EXTRA_TOKEN = "io.reclone.engine.extra.TOKEN"
    const val EXTRA_APK_PATH = "io.reclone.engine.extra.APK_PATH"
    const val EXTRA_MAIN_ACTIVITY = "io.reclone.engine.extra.MAIN_ACTIVITY"
    const val EXTRA_LABEL = "io.reclone.engine.extra.LABEL"
    const val EXTRA_PERMISSIONS = "io.reclone.engine.extra.PERMISSIONS"

    /** Permissions the user already granted; the guest seeds its decision table from this. */
    const val EXTRA_GRANTED_PERMISSIONS = "io.reclone.engine.extra.GRANTED_PERMISSIONS"
    const val EXTRA_PROCESS_NAME = "io.reclone.engine.extra.PROCESS_NAME"

    /** Intent that starts the generated guest service of [LaunchSpec.slot]. */
    fun intentFor(context: Context, spec: LaunchSpec): Intent {
        val component = ComponentName(
            context.packageName,
            VirtualComponentCatalog.serviceClassName(spec.slot)
        )
        return Intent().setComponent(component).apply {
            putExtra(EXTRA_SLOT_INDEX, spec.slot)
            putExtra(EXTRA_SESSION_ID, spec.sessionId)
            putExtra(EXTRA_PACKAGE_NAME, spec.packageName)
            putExtra(EXTRA_USER_ID, spec.userId)
            putExtra(EXTRA_TOKEN, spec.token)
            putExtra(EXTRA_APK_PATH, spec.apkPath)
            putExtra(EXTRA_MAIN_ACTIVITY, spec.mainActivity)
            putExtra(EXTRA_LABEL, spec.label)
            putStringArrayListExtra(EXTRA_PERMISSIONS, ArrayList(spec.permissions))
            putStringArrayListExtra(
                EXTRA_GRANTED_PERMISSIONS,
                ArrayList(spec.grantedPermissions)
            )
            putExtra(EXTRA_PROCESS_NAME, spec.processName)
        }
    }
}
