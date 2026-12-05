package io.reclone.engine.install

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Engine-owned on-disk layout of one virtual app.
 *
 * The shape mirrors a real Android install, so paths, path-based SDK checks and
 * `getFilesDir().getParentFile()` tricks all behave the way they do on a device:
 *
 * ```
 * <host data>/virtual/
 *   system/                          engine state
 *   apps/<pkg>/base.apk              APK copy (shared by every virtual user)
 *   apps/<pkg>/split/<name>.apk      split APK set
 *   apps/<pkg>/lib/<native libs>     extracted .so files
 *   apps/<pkg>/manifest.conf         install metadata
 *   users/<uid>/<pkg>/{files,cache,databases,lib}
 *   users_de/<uid>/<pkg>
 * ```
 *
 * External storage is not inside this private tree: it lives in the host's app-specific external
 * directory, one subtree per virtual user, and the guest's own path is preserved below it:
 *
 * ```
 * /storage/emulated/0/Android/data/<host>/virtual/<uid>/storage/emulated/<n>/Android/data/<pkg>
 * /storage/emulated/0/Android/data/<host>/virtual/<uid>/storage/emulated/<n>/Android/obb/<pkg>
 * ```
 *
 * The app directory is shared by every virtual user while the data directories are per user, so a
 * second profile or a reinstall cannot disturb the other's data.
 *
 * Pure path/IO logic (no Android types) so it can be unit tested on the JVM.
 */
class VirtualPackageLayout(
    private val root: File,
    /**
     * The host's app-specific external directory, i.e. `/storage/emulated/0/Android/data/<host>`.
     *
     * Virtual external storage lives inside it rather than in the host's private data dir, so the
     * guest's "external" storage is real external storage: visible in a file manager, shared with
     * the host's own `getExternalFilesDir`, and reachable without any storage permission.
     */
    val externalRoot: File,
    val userId: Int,
    val packageName: String,
    /**
     * The Android user the host itself runs as (`0` on a normal device, `10` in a work profile).
     *
     * The guest always sees the canonical `/storage/emulated/<n>` spelling, and that number is part
     * of the path it sees, so the guest's tree keeps it too instead of pretending everyone is
     * user 0.
     */
    val emulatedUser: Int = 0
) {

    /** `virtual/system` — engine-wide state files. */
    val systemDir: File = File(root, SYSTEM_DIR)

    /** `virtual/apps/<pkg>` — the app, shared by all virtual users. */
    val appDir: File = File(File(root, APPS_DIR), requireSafeName(packageName))

    /** `virtual/apps/<pkg>/base.apk` — the copy the guest class loader loads. */
    val apkFile: File = File(appDir, BASE_APK)

    /** `virtual/apps/<pkg>/lib` — extracted native libraries. */
    val libDir: File = File(appDir, LIB_DIR)

    /** `virtual/apps/<pkg>/split` — the split set; every file is `<splitName>.apk`. */
    val splitsDir: File = File(appDir, SPLIT_DIR)

    /** `virtual/apps/<pkg>/manifest.conf` — install metadata (was `package.conf`). */
    val packageConf: File = File(appDir, MANIFEST_CONF)

    /** `virtual/users/<uid>/<pkg>` — `ApplicationInfo.dataDir` for the guest. */
    val dataDir: File = File(File(File(root, USERS_DIR), userId.toString()),
        requireSafeName(packageName))

    /** The guest's `getFilesDir()`. */
    val filesDir: File = File(dataDir, "files")

    /** The guest's `getCacheDir()`. */
    val cacheDir: File = File(dataDir, "cache")

    /** The guest's `getDatabasesDir()`. */
    val databasesDir: File = File(dataDir, "databases")

    /** The guest's `getDir("lib", 0)`; not the native library path (that is [libDir]). */
    val dataLibDir: File = File(dataDir, LIB_DIR)

    /** `virtual/users_de/<uid>/<pkg>` — `deviceProtectedDataDir` for the guest. */
    val deDataDir: File = File(File(File(root, USERS_DE_DIR), userId.toString()),
        requireSafeName(packageName))

    /**
     * The guest's `/storage/emulated/<n>` for this virtual user:
     * `<external>/virtual/<uid>/storage/emulated/<n>`.
     *
     * The guest's whole path is preserved below the per-user root — it sees
     * `/storage/emulated/<n>/Android/data/<pkg>` and that is exactly where the files live. Cutting
     * the guest path short would make the mapped tree unrecognisable on disk and would put
     * `Android/data` and `Android/obb` next to each other, which no tool understands.
     */
    val externalUserDir: File = externalUserDirFor(externalRoot, userId, emulatedUser)

    /**
     * Maps `/storage/emulated/<n>/Android/data/<pkg>` for the guest:
     * `<external>/virtual/<uid>/storage/emulated/<n>/Android/data/<pkg>`.
     */
    val externalDir: File =
        File(externalUserDir, "$ANDROID_DIR/$DATA_DIR/${requireSafeName(packageName)}")

    /**
     * Maps `/storage/emulated/<n>/Android/obb/<pkg>` for the guest.
     *
     * Kept apart from [externalDir] like the real layout: apps that ship an OBB expansion find it
     * where they look for it, and a data wipe of one does not take the other with it.
     */
    val externalObbDir: File =
        File(externalUserDir, "$ANDROID_DIR/$OBB_DIR/${requireSafeName(packageName)}")

    /** Created before the APK is copied so a half-written install is never loadable. */
    fun directories(): List<File> = listOf(
        systemDir,
        appDir,
        libDir,
        splitsDir,
        dataDir,
        filesDir,
        cacheDir,
        databasesDir,
        dataLibDir,
        deDataDir,
        externalDir,
        externalObbDir
    )

    /** The split APK file a split name is stored under. */
    fun splitFile(splitName: String): File = File(splitsDir, splitName + APK_SUFFIX)

    /** Split APKs present on disk, ordered by name so the dex path is deterministic. */
    fun splitFiles(): List<File> {
        val files = splitsDir.listFiles { file -> file.isFile && file.name.endsWith(APK_SUFFIX) }
            ?: return emptyList()
        return files.sortedBy { it.name }
    }

    /** Split names of the split APKs present on disk, ordered like [splitFiles]. */
    fun splitNames(): List<String> = splitFiles().map { splitNameOf(it) }

    /** Every APK the guest class loader and the resource manager need, base first. */
    fun codePaths(): List<File> = listOfNotNull(apkFile.takeIf { it.isFile }) + splitFiles()

    fun isInstalled(): Boolean = apkFile.isFile && apkFile.length() > 0L

    /** Removes the APK copy and every virtual user's data for this package. */
    fun deleteRecursively(): Boolean {
        var ok = true
        for (directory in listOf(appDir, dataDir, deDataDir, externalDir, externalObbDir)) {
            if (directory.exists() && !directory.deleteRecursively()) {
                ok = false
            }
        }
        return ok
    }

    /**
     * Removes only this virtual user's data.
     *
     * The APK copy in `data/app/<pkg>` is shared by every virtual user, so it is deleted only once
     * the last user of this package is gone. Deleting it unconditionally would mean that
     * uninstalling an app for one user breaks it for all the others.
     */
    fun deleteForUser(): Boolean {
        var ok = true
        for (directory in listOf(dataDir, deDataDir, externalDir, externalObbDir)) {
            if (directory.exists() && !directory.deleteRecursively()) {
                ok = false
            }
        }
        if (!anotherUserHasPackage() && appDir.exists() && !appDir.deleteRecursively()) {
            ok = false
        }
        return ok
    }

    /** True when a virtual user other than [userId] still has data or external storage here. */
    private fun anotherUserHasPackage(): Boolean {
        val userRoots = listOf(File(root, USERS_DIR), File(externalRoot, VIRTUAL_DIR))
        for (userRoot in userRoots) {
            for (user in userRoot.listFiles() ?: continue) {
                if (!user.isDirectory || user.name == userId.toString()) {
                    continue
                }
                if (File(user, packageName).exists() || File(File(user, OBB_DIR), packageName).exists()) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Moves an install written by the pre-`blackbox` layout into this one.
     *
     * Older builds kept everything in `files/engine-files/engine-virtual/<uid>/<pkg>` with the
     * guest data directly in `<base>/data`. That is not a package-shaped directory, so the move is
     * done once here instead of asking the user to re-add every app.
     *
     * @return `true` when `legacy` was migrated (or did not need migration)
     */
    fun migrateFrom(legacy: File?): Boolean {
        if (legacy == null || !legacy.isDirectory) {
            return true
        }
        if (isInstalled() && File(legacy, BASE_APK).let { it.exists() && it.length() == apkFile.length() }) {
            // Already migrated; the old directory is only stale garbage now.
            legacy.deleteRecursively()
            return true
        }
        directories().forEach { it.mkdirs() }
        fun move(from: File, to: File) {
            if (from.exists()) {
                merge(from, to)
            }
        }
        move(File(legacy, BASE_APK), apkFile)
        move(File(legacy, LIB_DIR), libDir)
        // The pre-layout build used `<base>/data` as the guest's files dir; it maps onto the new
        // `files/` so an app keeps its databases and shared preferences.
        move(File(legacy, "data"), filesDir)
        move(File(legacy, "files"), filesDir)
        move(File(legacy, "cache"), cacheDir)
        move(File(legacy, "databases"), databasesDir)
        move(File(legacy, "split"), splitsDir)
        move(File(legacy, LEGACY_PACKAGE_CONF), packageConf)
        val installed = isInstalled()
        if (installed) {
            // Only drop the old tree once the new one is usable. If the base APK was missing, the
            // remaining files stay where they are instead of being destroyed.
            legacy.deleteRecursively()
        }
        return installed
    }

    /**
     * Merges [from] into [to]: a rename when the source and target share a filesystem (they always
     * do here, both live under the host's data dir), otherwise a recursive copy followed by a
     * delete. Returns `false` when nothing could be moved.
     */
    private fun merge(from: File, to: File): Boolean {
        if (!from.exists()) {
            return false
        }
        if (!to.exists()) {
            to.parentFile?.mkdirs()
            if (from.renameTo(to)) {
                return true
            }
        }
        if (from.isDirectory) {
            to.mkdirs()
            val children = from.listFiles() ?: return false
            var ok = true
            for (child in children) {
                ok = merge(child, File(to, child.name)) && ok
            }
            if (ok) {
                from.deleteRecursively()
            }
            return ok
        }
        return try {
            to.parentFile?.mkdirs()
            from.copyTo(to, overwrite = true)
            from.delete()
        } catch (error: Exception) {
            false
        }
    }

    /** Metadata stored beside the APK; the pre-rename `package.conf` is still read. */
    fun readConf(): PackageConf? =
        PackageConf.read(packageConf) ?: PackageConf.read(File(appDir, LEGACY_PACKAGE_CONF))

    fun writeConf(conf: PackageConf): Boolean = conf.write(packageConf)

    companion object {
        /** The engine's private root: `<host data>/virtual`. */
        const val ROOT_DIR = "virtual"
        const val SYSTEM_DIR = "system"

        /** `virtual/apps/<pkg>` — APK copies, shared by every virtual user. */
        const val APPS_DIR = "apps"

        /** `virtual/users/<uid>/<pkg>` — the guest's `dataDir`. */
        const val USERS_DIR = "users"

        /** `virtual/users_de/<uid>/<pkg>` — the guest's `deviceProtectedDataDir`. */
        const val USERS_DE_DIR = "users_de"

        /** `<external>/Android/data/<host>/virtual` — the virtual external storage root. */
        const val VIRTUAL_DIR = "virtual"

        /**
         * Below `virtual/<uid>/` the guest's own path is preserved verbatim:
         * `storage/emulated/<n>/Android/data/<pkg>`.
         */
        const val STORAGE_DIR = "storage"
        const val EMULATED_DIR = "emulated"
        const val ANDROID_DIR = "Android"
        const val DATA_DIR = "data"

        /** `<external>/.../storage/emulated/<n>/Android/obb/<pkg>` — the guest's OBB mapping. */
        const val OBB_DIR = "obb"
        const val LIB_DIR = "lib"
        const val SPLIT_DIR = "split"
        const val BASE_APK = "base.apk"
        const val APK_SUFFIX = ".apk"

        /** Install metadata beside the APK. */
        const val MANIFEST_CONF = "manifest.conf"

        /*
         * Legacy names. They are read only by the migration paths below and must never be used to
         * build a path for a new install: the `blackbox/` tree and `package.conf` are what earlier
         * builds wrote.
         */

        /** Earlier private root: `<host data>/blackbox`. */
        const val LEGACY_BLACKBOX_DIR = "blackbox"
        const val LEGACY_DATA_DIR = "data"
        const val LEGACY_APP_DIR = "app"
        const val LEGACY_USER_DIR = "user"
        const val LEGACY_DE_USER_DIR = "user_de"
        const val LEGACY_EXTERNAL_DIR = "external"
        const val LEGACY_PACKAGE_CONF = "package.conf"

        /** Pre-`blackbox` install root, migrated on first use. */
        const val LEGACY_ROOT_DIR = "engine-files"
        const val LEGACY_VIRTUAL_DIR = "engine-virtual"

        private val SAFE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")
        private val SAFE_SPLIT = Regex("[A-Za-z0-9_.-]+")

        fun isSafePackageName(packageName: String): Boolean = SAFE_NAME.matches(packageName)

        /** A split name becomes a file name, so it must not contain a separator or a `..`. */
        fun isSafeSplitName(splitName: String): Boolean =
            SAFE_SPLIT.matches(splitName) && splitName != "." && splitName != ".."

        fun splitNameOf(file: File): String = file.name.removeSuffix(APK_SUFFIX)

        /**
         * The private root: `<app data>/virtual`, i.e. the parent of the cache directory.
         * Kept as a pure helper (`File` in, `File` out) so the layout stays JVM-testable.
         */
        @JvmStatic
        fun rootFor(cacheDir: File): File =
            File(cacheDir.parentFile ?: cacheDir, ROOT_DIR)

        /**
         * The guest data dir of an installed app, derived from its `base.apk` path:
         * `virtual/apps/<pkg>/base.apk` -> `virtual/users/<uid>/<pkg>`.
         *
         * Used by the launch path, which only knows the APK path it stored for the app.
         */
        @JvmStatic
        fun dataDirFor(apkFile: File, userId: Int, packageName: String): File? {
            val root = rootOf(apkFile, packageName) ?: return null
            return File(File(File(root, USERS_DIR), userId.toString()), packageName)
        }

        /** `virtual/users_de/<uid>/<pkg>` for the same install, or `null` when the shape differs. */
        @JvmStatic
        fun deDataDirFor(apkFile: File, userId: Int, packageName: String): File? {
            val root = rootOf(apkFile, packageName) ?: return null
            return File(File(File(root, USERS_DE_DIR), userId.toString()), packageName)
        }

        /**
         * The guest's `/storage/emulated/<n>` for one virtual user:
         * `<externalRoot>/virtual/<uid>/storage/emulated/<emulatedUser>`.
         */
        @JvmStatic
        fun externalUserDirFor(externalRoot: File, userId: Int, emulatedUser: Int): File =
            File(File(externalRoot, VIRTUAL_DIR), "$userId/$STORAGE_DIR/$EMULATED_DIR/$emulatedUser")

        /** The mapped `/storage/emulated/<n>/Android/data/<pkg>` directory for one virtual user. */
        @JvmStatic
        fun externalDirFor(
            externalRoot: File,
            userId: Int,
            packageName: String,
            emulatedUser: Int = 0
        ): File = File(
            externalUserDirFor(externalRoot, userId, emulatedUser),
            "$ANDROID_DIR/$DATA_DIR/$packageName"
        )

        /** The mapped `/storage/emulated/<n>/Android/obb/<pkg>` directory for one virtual user. */
        @JvmStatic
        fun externalObbDirFor(
            externalRoot: File,
            userId: Int,
            packageName: String,
            emulatedUser: Int = 0
        ): File = File(
            externalUserDirFor(externalRoot, userId, emulatedUser),
            "$ANDROID_DIR/$OBB_DIR/$packageName"
        )

        /**
         * Every guest-visible spelling of emulated storage, mapped into that user's sandbox.
         *
         * The **whole** storage root is redirected, not only `Android/data/<pkg>`: an app that
         * opens `/sdcard/DCIM/photo.jpg` must read the copy inside its own virtual user instead of
         * the device's real photo. That is what makes the virtual user directory the only
         * filesystem the guest can reach.
         *
         * App code hardcodes any of these roots (`/sdcard`, `/mnt/sdcard`,
         * `/storage/self/primary`, `/mnt/user/0/primary`, `/data/media/0`, and on a secondary
         * profile `/storage/emulated/10`), so all of them resolve to the same subtree. Returning a
         * map is what makes that checkable: one guest path can only ever have one target, and a
         * test pins it.
         */
        @JvmStatic
        fun externalRules(
            packageName: String,
            emulatedUser: Int,
            externalUserDir: File,
            emulatedRoot: String = ""
        ): Map<String, File> {
            val safeName = requireSafeName(packageName)
            val canonical = "/storage/emulated/$emulatedUser"
            val roots = listOf(
                canonical,
                "/storage/emulated/0",
                "/sdcard",
                "/mnt/sdcard",
                "/storage/self/primary",
                "/mnt/user/$emulatedUser/primary",
                "/mnt/user/0/primary",
                // The real directory behind /storage/emulated/<n>; some native code uses it.
                "/data/media/$emulatedUser",
                "/data/media/0",
                emulatedRoot.trimEnd('/')
            ).filter { it.isNotEmpty() }.distinct()
            val rules = LinkedHashMap<String, File>()
            for (root in roots) {
                // The root itself: everything below it belongs to this virtual user alone.
                rules[root] = externalUserDir
                // Kept explicit so data and obb stay separate trees even if the root rule changes:
                // `/sdcard/Android/data/<pkg>` and `/storage/emulated/0/Android/data/<pkg>` are the
                // same directory, not two copies.
                rules["$root/$ANDROID_DIR/$DATA_DIR/$safeName"] =
                    File(externalUserDir, "$ANDROID_DIR/$DATA_DIR/$safeName")
                rules["$root/$ANDROID_DIR/$OBB_DIR/$safeName"] =
                    File(externalUserDir, "$ANDROID_DIR/$OBB_DIR/$safeName")
            }
            return rules
        }

        /**
         * `<root>` of `<root>/apps/<pkg>/base.apk`, or `null` for any other shape.
         *
         * The shape is validated rather than assumed: an install made by an older build lives in
         * `engine-virtual/<uid>/<pkg>/base.apk` or in `blackbox/data/app/<pkg>/base.apk`, and
         * deriving a root from those would silently point the guest at an empty data directory
         * instead of its real data.
         */
        private fun rootOf(apkFile: File?, packageName: String): File? {
            val appDir = apkFile?.parentFile ?: return null
            if (appDir.name != packageName) return null
            val appsRoot = appDir.parentFile ?: return null
            if (appsRoot.name != APPS_DIR) return null
            return appsRoot.parentFile
        }

        /** Legacy install root for one user: `<files>/engine-files/engine-virtual/<uid>`. */
        @JvmStatic
        fun legacyUserRoot(filesDir: File, userId: Int): File =
            File(File(File(filesDir, LEGACY_ROOT_DIR), LEGACY_VIRTUAL_DIR), userId.toString())

        /**
         * Moves a whole `blackbox/` tree written by an earlier build into the current layout.
         *
         * The old root held every package, so this runs once for the tree rather than per app:
         * `blackbox/system` becomes `virtual/system`, every package directory under
         * `blackbox/data/app` moves to `virtual/apps`, `blackbox/data/user` to `virtual/users`
         * and `blackbox/data/user_de` to `virtual/users_de`. The guest's external storage — which
         * used to live inside the private root, invisible to the user — moves into the host's
         * external directory.
         *
         * Nothing is overwritten: an existing file in the new tree wins, and a legacy file is only
         * removed once its content is in place.
         *
         * @return `true` when no legacy tree is left to migrate
         */
        @JvmStatic
        fun migrateFromBlackBoxTree(
            blackboxRoot: File,
            root: File,
            externalRoot: File,
            emulatedUser: Int = 0
        ): Boolean {
            if (!blackboxRoot.isDirectory) {
                return true
            }
            val legacyData = File(blackboxRoot, LEGACY_DATA_DIR)
            var ok = moveTree(File(blackboxRoot, SYSTEM_DIR), File(root, SYSTEM_DIR))
            ok = moveTree(File(legacyData, LEGACY_APP_DIR), File(root, APPS_DIR)) && ok
            ok = moveTree(File(legacyData, LEGACY_USER_DIR), File(root, USERS_DIR)) && ok
            ok = moveTree(File(legacyData, LEGACY_DE_USER_DIR), File(root, USERS_DE_DIR)) && ok
            ok = migrateLegacyExternal(blackboxRoot, externalRoot, emulatedUser) && ok
            if (ok) {
                blackboxRoot.deleteRecursively()
            }
            return ok
        }

        /**
         * Moves `blackbox/external/<uid>/<pkg>` into the guest's full-path tree.
         *
         * The pre-rename layout had one flat directory per package used for both `Android/data`
         * and `Android/obb`; it lands under `Android/data` here, which is where its content was
         * written, and an `obb` sub-directory inside it is left untouched.
         */
        private fun migrateLegacyExternal(
            blackboxRoot: File,
            externalRoot: File,
            emulatedUser: Int
        ): Boolean {
            val legacy = File(blackboxRoot, LEGACY_EXTERNAL_DIR)
            if (!legacy.isDirectory) {
                return true
            }
            var ok = true
            for (userDir in legacy.listFiles().orEmpty().filter { it.isDirectory }) {
                val userId = userDir.name.toIntOrNull() ?: continue
                for (packageDir in userDir.listFiles().orEmpty().filter { it.isDirectory }) {
                    val target = externalDirFor(externalRoot, userId, packageDir.name, emulatedUser)
                    ok = moveTree(packageDir, target) && ok
                }
                // Only removes the directory when everything inside could be moved.
                userDir.delete()
            }
            legacy.delete()
            return ok
        }

        /** Recursively merges [from] into [to], keeping whatever the target already holds. */
        private fun moveTree(from: File, to: File): Boolean {
            if (!from.exists()) {
                return true
            }
            if (from.isDirectory) {
                to.mkdirs()
                var ok = true
                for (child in from.listFiles() ?: return false) {
                    ok = moveTree(child, File(to, child.name)) && ok
                }
                if (ok) {
                    from.deleteRecursively()
                }
                return ok
            }
            if (to.exists()) {
                // The new tree already has this file; the legacy copy is redundant.
                from.delete()
                return true
            }
            to.parentFile?.mkdirs()
            if (from.renameTo(to)) {
                return true
            }
            return try {
                from.copyTo(to, overwrite = true)
                from.delete()
            } catch (error: Exception) {
                false
            }
        }

        private fun requireSafeName(packageName: String): String {
            require(isSafePackageName(packageName)) {
                "Unsafe package name for a virtual directory: $packageName"
            }
            return packageName
        }
    }
}

/**
 * Contents of `virtual/apps/<pkg>/manifest.conf` (older installs: `package.conf`).
 *
 * BlackBox stores a parcelled `BPackageSettings` there; ReClone only needs enough to re-open an
 * install after the process died, and a plain `key=value` file is readable from any process and
 * survives a version bump (unknown keys are ignored).
 */
data class PackageConf(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val mainActivity: String,
    val splitNames: List<String> = emptyList(),
    val installedAt: Long = System.currentTimeMillis()
) {

    fun serialize(): String {
        val fields = linkedMapOf(
            "packageName" to packageName,
            "label" to label,
            "versionName" to versionName,
            "versionCode" to versionCode.toString(),
            "mainActivity" to mainActivity,
            "splitNames" to splitNames.joinToString(","),
            "installedAt" to installedAt.toString()
        )
        return fields.entries.joinToString("\n") { (key, value) ->
            key + "=" + URLEncoder.encode(value, "UTF-8")
        }
    }

    fun write(target: File): Boolean = try {
        target.parentFile?.mkdirs()
        target.writeText(serialize(), Charsets.UTF_8)
        true
    } catch (error: Exception) {
        false
    }

    companion object {
        fun read(source: File): PackageConf? {
            if (!source.isFile) return null
            return try {
                parse(source.readText(Charsets.UTF_8))
            } catch (error: Exception) {
                null
            }
        }

        fun parse(text: String): PackageConf? {
            val values = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val separator = trimmed.indexOf('=')
                if (separator <= 0) continue
                val key = trimmed.substring(0, separator).trim()
                val value = trimmed.substring(separator + 1).trim()
                values[key] = try {
                    URLDecoder.decode(value, "UTF-8")
                } catch (error: Exception) {
                    value
                }
            }
            val packageName = values["packageName"] ?: return null
            return PackageConf(
                packageName = packageName,
                label = values["label"] ?: packageName,
                versionName = values["versionName"].orEmpty(),
                versionCode = values["versionCode"]?.toLongOrNull() ?: 0L,
                mainActivity = values["mainActivity"].orEmpty(),
                splitNames = values["splitNames"]
                    ?.split(",")
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList(),
                installedAt = values["installedAt"]?.toLongOrNull()
                    ?: System.currentTimeMillis()
            )
        }
    }
}

/** One activity declared by an APK, reduced to what launch resolution needs. */
data class ComponentCandidate(
    val name: String,
    val enabled: Boolean,
    val actions: List<String> = emptyList(),
    val categories: List<String> = emptyList()
)

/**
 * Chooses the component a launcher starts.
 *
 * For installed host apps the engine already has an authoritative answer from
 * `PackageManager.getLaunchIntentForPackage`. For standalone APK files the manifest's intent
 * filters are not exposed by `PackageManager.getPackageArchiveInfo`, so this resolver takes an
 * explicit launcher component when available and otherwise falls back to a documented,
 * deterministic heuristic (MAIN+LAUNCHER flags, then name conventions, then first enabled).
 */
object MainActivityResolver {

    fun pick(candidates: List<ComponentCandidate>): String? {
        if (candidates.isEmpty()) return null
        val enabled = candidates.filter { it.enabled }
        if (enabled.isEmpty()) return null

        enabled.firstOrNull { it.isLauncher() }?.let { return it.name }
        enabled.firstOrNull { it.actions.contains(ACTION_MAIN) }?.let { return it.name }
        enabled.firstOrNull { NAME_HINTS.any { hint -> it.name.contains(hint, ignoreCase = true) } }
            ?.let { return it.name }
        return enabled.first().name
    }

    private fun ComponentCandidate.isLauncher(): Boolean =
        actions.contains(ACTION_MAIN) && categories.contains(CATEGORY_LAUNCHER)

    private const val ACTION_MAIN = "android.intent.action.MAIN"
    private const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER"

    private val NAME_HINTS = listOf("launcher", "main", "splash", "home", "start")
}

/**
 * Checks whether an APK's native libraries can run on this device.
 *
 * An APK with only `lib/x86` code on an arm64 device installs fine and then dies in the guest
 * process with `UnsatisfiedLinkError`, so this is rejected during installation instead.
 */
object AbiSupport {

    /**
     * @param apkAbiDirectories ABI directory names found under `lib/` in the APK (e.g. `arm64-v8a`).
     * @param supportedAbis Device ABIs, most preferred first (`Build.SUPPORTED_ABIS`).
     */
    fun check(apkAbiDirectories: Set<String>, supportedAbis: List<String>): AbiVerdict {
        if (apkAbiDirectories.isEmpty()) return AbiVerdict.NoNativeCode
        val supported = apkAbiDirectories.filter { it in supportedAbis }
        if (supported.isEmpty()) return AbiVerdict.Unsupported(apkAbiDirectories, supportedAbis)
        // Most preferred device ABI wins, mirroring the platform loader's own ordering.
        val best = supportedAbis.firstOrNull { it in supported }
            ?: supported.first()
        return AbiVerdict.Supported(best)
    }

    sealed class AbiVerdict {
        /** Pure Java/Kotlin APK: nothing to match. */
        object NoNativeCode : AbiVerdict()

        /** At least one bundled ABI is usable; [abi] is the one the loader would pick. */
        data class Supported(val abi: String) : AbiVerdict()

        data class Unsupported(
            val apkAbis: Set<String>,
            val deviceAbis: List<String>
        ) : AbiVerdict()
    }
}
