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
            root = VirtualPackageLayout.rootFor(context.cacheDir),
            externalRoot = hostExternalRoot(context),
            userId = userId,
            packageName = packageName
        )
}
