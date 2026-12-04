package io.reclone.engine.launch

import io.reclone.engine.api.VirtualAppInfo

/**
 * Everything the guest process needs for one launch, carried through the process allocator.
 *
 * This is the host's authoritative statement of identity: the guest must not derive its
 * package name, APK path or permissions from anything else, and the [token] it presents when
 * registering must match the session that produced this spec.
 */
data class LaunchSpec(
    val sessionId: Int,
    val packageName: String,
    val userId: Int,
    val slot: Int,
    val token: String,
    val apkPath: String,
    val mainActivity: String,
    val label: String,
    val permissions: List<String>,
    val processName: String
) {
    val isUsable: Boolean
        get() = apkPath.isNotEmpty() && mainActivity.isNotEmpty() && slot >= 0

    companion object {
        fun from(
            session: LaunchSessionRegistry.Session,
            app: VirtualAppInfo,
            slot: Int,
            processName: String
        ): LaunchSpec = LaunchSpec(
            sessionId = session.id,
            packageName = app.packageName,
            userId = app.userId,
            slot = slot,
            token = session.token,
            apkPath = app.virtualApkPath,
            mainActivity = app.mainActivity,
            label = app.label,
            permissions = app.requestedPermissions,
            processName = processName
        )
    }
}
