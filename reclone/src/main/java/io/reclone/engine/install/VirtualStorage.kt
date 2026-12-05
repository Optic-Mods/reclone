package io.reclone.engine.install

import android.content.Context
import android.os.Environment
import io.reclone.engine.diagnostics.Log
import java.io.File

/**
 * Resolves the two roots every virtual app's storage hangs off.
 *
 * There are deliberately two, because Android itself splits them:
 *
 * - **private** — the host's internal data dir (`/data/user/<uid>/<host>`). Holds the APK copies
 *   and the guest's `dataDir`/`deviceProtectedDataDir`. Not visible to the user, not affected by
 *   the guest's own external permissions.
 * - **external** — the host's app-specific external dir
 *   (`/storage/emulated/0/Android/data/<host>`). Holds every virtual user's emulated
 *   `Android/data/<pkg>` and `Android/obb/<pkg>` tree under `virtual/<uid>/`.
 *
 * Keeping external storage in the *external* root is what makes a cloned app behave like an
 * installed one: its downloads show up in a file manager, survive "Clear data" of the host, and
 * need no storage permission, because the host's own app-specific directory is always writable.
 */
object VirtualStorage {

    private const val TAG = "VirtualStorage"

    /**
     * The host's app-specific external directory, i.e. `/storage/emulated/0/Android/data/<host>`.
     *
     * `getExternalFilesDir(null)` returns `.../Android/data/<host>/files`, so its parent is the
     * directory that also owns `cache/` and every other per-app external folder. When external
     * storage is not mounted (or is emulated per user on a secondary profile) the path is built
     * from [Environment] instead, and a final fallback keeps the engine working in a device state
     * where neither is available: a guest without external storage is better than a crash.
     */
    @JvmStatic
    fun hostExternalRoot(context: Context): File {
        val files = context.getExternalFilesDir(null)
        if (files != null) {
            return files.parentFile ?: files
        }
        val emulated = Environment.getExternalStorageDirectory()
        if (emulated != null) {
            return File(File(emulated, "Android/data"), context.packageName)
        }
        Log.w(TAG, "external storage unavailable; keeping virtual storage in private data")
        return File(context.filesDir, "external")
    }

    /** The layout of one virtual app for one virtual user. */
    @JvmStatic
    fun layout(context: Context, packageName: String, userId: Int): VirtualPackageLayout =
        VirtualPackageLayout(
            root = privateRoot(context),
            externalRoot = hostExternalRoot(context),
            userId = userId,
            packageName = packageName,
            emulatedUser = emulatedUserId()
        )

    /**
     * The Android user the host process runs as: `0` normally, `10` in a work profile.
     *
     * The guest is shown `/storage/emulated/<n>` with this number, so its on-disk tree keeps the
     * same number. Unparseable (a vendor build with an odd path) falls back to `0`.
     */
    @JvmStatic
    fun emulatedUserId(): Int {
        val path = Environment.getExternalStorageDirectory()?.name ?: return 0
        return path.toIntOrNull() ?: 0
    }

    /** The engine's private root, `<host data>/virtual`. */
    @JvmStatic
    fun privateRoot(context: Context): File = VirtualPackageLayout.rootFor(context.cacheDir)

    /**
     * The private root of builds before the rename: `<host data>/blackbox`.
     *
     * Only the migration reads this; nothing may write there again.
     */
    @JvmStatic
    fun legacyBlackBoxRoot(context: Context): File =
        File(context.cacheDir.parentFile ?: context.cacheDir,
            VirtualPackageLayout.LEGACY_BLACKBOX_DIR)

    /**
     * Moves a `blackbox/` tree written by an earlier build into the current layout.
     *
     * @return `true` when there is nothing left to migrate
     */
    @JvmStatic
    fun migrateLegacyTree(context: Context): Boolean =
        VirtualPackageLayout.migrateFromBlackBoxTree(
            legacyBlackBoxRoot(context),
            privateRoot(context),
            hostExternalRoot(context),
            emulatedUserId()
        )
}
