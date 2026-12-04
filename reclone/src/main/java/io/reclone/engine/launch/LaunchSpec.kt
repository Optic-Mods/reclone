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
    /**
     * Permissions the user already granted to this virtual app.
     *
     * Carried at launch so the guest starts with the real decisions instead of an empty table:
     * without it a permission granted in an earlier session is invisible to the guest until it
     * happens to request it again.
     */
    val grantedPermissions: List<String> = emptyList(),
    val processName: String
) {
    val isUsable: Boolean
        get() = apkPath.isNotEmpty() && mainActivity.isNotEmpty() && slot >= 0

    companion object {
        fun from(
            session: LaunchSessionRegistry.Session,
            app: VirtualAppInfo,
            slot: Int,
            processName: String,
            grantedPermissions: List<String> = emptyList()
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
            grantedPermissions = grantedPermissions,
            processName = processName
        )
    }
}
