package io.reclone.engine.launch

import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.install.VirtualPackageLayout
import io.reclone.engine.install.VirtualStorage
import java.io.File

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
    /**
     * Split APKs of this install (base first). The guest cannot resolve split resources or the
     * native libraries that live in an ABI split without them.
     */
    val splitApkPaths: List<String> = emptyList(),
    /** Split names matching [splitApkPaths], in the same order. */
    val splitNames: List<String> = emptyList(),
    /** `<root>/data/user/<uid>/<pkg>`; the guest's `ApplicationInfo.dataDir`. */
    val dataDir: String = "",
    /**
     * The guest's mapped `Android/data/<pkg>` directory:
     * `/storage/emulated/0/Android/data/<host>/virtual/<uid>/<pkg>`.
     *
     * Empty when the host could not resolve its external directory; the guest then derives the
     * same path from its own `Context`, so a launch is never blocked by it.
     */
    val externalDir: String = "",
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
            grantedPermissions: List<String> = emptyList(),
            /** The host's app-specific external dir; see `VirtualStorage.hostExternalRoot`. */
            externalRoot: File? = null
        ): LaunchSpec {
            val apk = File(app.virtualApkPath)
            return LaunchSpec(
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
                splitApkPaths = app.splitApkPaths,
                splitNames = app.splitNames,
                // Derived from the stored APK path so an install made by an older build (or one
                // whose record was migrated) still resolves to the right data directory.
                dataDir = VirtualPackageLayout.dataDirFor(apk, app.userId, app.packageName)
                    ?.absolutePath.orEmpty(),
                // Virtual external storage lives in the host's external dir, so it cannot be
                // derived from the APK path alone; without it the guest resolves it itself.
                externalDir = externalRoot
                    ?.let {
                        VirtualPackageLayout.externalDirFor(
                            it, app.userId, app.packageName, VirtualStorage.emulatedUserId()
                        )
                    }
                    ?.absolutePath.orEmpty(),
                processName = processName
            )
        }
    }
}
