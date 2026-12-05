package io.reclone.engine.install

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Engine-owned on-disk layout of one virtual app.
 *
 * The shape mirrors BlackBox's `BEnvironment` exactly, so paths, path-based SDK checks and
 * `getFilesDir().getParentFile()` tricks all behave the way they do in a real install:
 *
 * ```
 * <host data>/blackbox/
 *   system/                          engine state (BlackBox: user.conf, uid.conf, ...)
 *   data/app/<pkg>/base.apk          CopyExecutor -> getBaseApkDir
 *   data/app/<pkg>/lib/<native libs> CopyExecutor -> getAppLibDir
 *   data/app/<pkg>/split/<name>.apk  split APK set (BlackBox has no equivalent)
 *   data/app/<pkg>/package.conf      BPackageSettings -> getPackageConf
 *   data/user/<uid>/<pkg>/{files,cache,databases,lib}
 *   data/user_de/<uid>/<pkg>
 * ```
 *
 * External storage is not inside this private tree: it lives in the host's app-specific external
 * directory, one subtree per virtual user, so a guest's "external" files are real external files:
 *
 * ```
 * /storage/emulated/0/Android/data/<host>/virtual/<uid>/<pkg>      Android/data/<pkg>
 * /storage/emulated/0/Android/data/<host>/virtual/<uid>/obb/<pkg>  Android/obb/<pkg>
 * ```
 *
 * The app directory is shared by every virtual user (as in BlackBox) while the data directories
 * are per user, so a second profile or a reinstall cannot disturb the other's data.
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
    val packageName: String
) {

    /** `blackbox/system` — engine-wide state files. */
    val systemDir: File = File(root, SYSTEM_DIR)

    /** `blackbox/data/app/<pkg>` — the app, shared by all virtual users. */
    val appDir: File = File(File(File(root, DATA_DIR), APP_DIR), requireSafeName(packageName))

    /** `blackbox/data/app/<pkg>/base.apk` — exactly `BEnvironment.getBaseApkDir`. */
    val apkFile: File = File(appDir, BASE_APK)

    /** `blackbox/data/app/<pkg>/lib` — exactly `BEnvironment.getAppLibDir`. */
    val libDir: File = File(appDir, LIB_DIR)

    /** `blackbox/data/app/<pkg>/split` — the split set; every file is `<splitName>.apk`. */
    val splitsDir: File = File(appDir, SPLIT_DIR)

    /** `blackbox/data/app/<pkg>/package.conf` — exactly `BEnvironment.getPackageConf`. */
    val packageConf: File = File(appDir, PACKAGE_CONF)

    /** `blackbox/data/user/<uid>/<pkg>` — `ApplicationInfo.dataDir` for the guest. */
    val dataDir: File = File(File(userBase(root, USER_DIR), userId.toString()),
        requireSafeName(packageName))

    /** The guest's `getFilesDir()`. */
    val filesDir: File = File(dataDir, "files")

    /** The guest's `getCacheDir()`. */
    val cacheDir: File = File(dataDir, "cache")

    /** The guest's `getDatabasesDir()`. */
    val databasesDir: File = File(dataDir, "databases")

    /** The guest's `getDir("lib", 0)`; not the native library path (that is [libDir]). */
    val dataLibDir: File = File(dataDir, LIB_DIR)

    /** `blackbox/data/user_de/<uid>/<pkg>` — `deviceProtectedDataDir` for the guest. */
    val deDataDir: File = File(File(userBase(root, DE_USER_DIR), userId.toString()),
        requireSafeName(packageName))

    /**
     * Maps `/storage/emulated/0/Android/data/<pkg>` for the guest:
     * `<external>/Android/data/<host>/virtual/<uid>/<pkg>`.
     */
    val externalDir: File = externalDirFor(externalRoot, userId, packageName)

    /**
     * Maps `/storage/emulated/0/Android/obb/<pkg>` for the guest.
     *
     * Kept apart from [externalDir] like the real layout: apps that ship an OBB expansion find it
     * where they look for it, and a data wipe of one does not take the other with it.
     */
    val externalObbDir: File = externalObbDirFor(externalRoot, userId, packageName)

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
        val userRoots = listOf(File(File(root, DATA_DIR), USER_DIR), File(externalRoot, VIRTUAL_DIR))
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
        move(File(legacy, PACKAGE_CONF), packageConf)
        // External storage used to live in `<root>/external/<uid>/<pkg>`; move it into the host's
        // app-specific external directory so an app keeps its downloads and caches.
        move(File(File(root, EXTERNAL_DIR), "$userId/$packageName"), externalDir)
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

    /** Metadata stored beside the APK, like BlackBox's `package.conf`. */
    fun readConf(): PackageConf? = PackageConf.read(packageConf)

    fun writeConf(conf: PackageConf): Boolean = conf.write(packageConf)

    companion object {
        /** The virtual root, `BEnvironment.sVirtualRoot`. */
        const val ROOT_DIR = "blackbox"
        const val SYSTEM_DIR = "system"
        const val DATA_DIR = "data"
        const val APP_DIR = "app"
        const val USER_DIR = "user"
        const val DE_USER_DIR = "user_de"
        /** Legacy location of external storage inside the private root; migrated on first use. */
        const val EXTERNAL_DIR = "external"

        /** `<external>/Android/data/<host>/virtual` — the virtual external storage root. */
        const val VIRTUAL_DIR = "virtual"

        /** `<external>/.../virtual/<uid>/obb/<pkg>` — the guest's `Android/obb` mapping. */
        const val OBB_DIR = "obb"
        const val LIB_DIR = "lib"
        const val SPLIT_DIR = "split"
        const val BASE_APK = "base.apk"
        const val APK_SUFFIX = ".apk"
        const val PACKAGE_CONF = "package.conf"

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
         * BlackBox's root: `<app data>/blackbox`, i.e. the parent of the cache directory.
         * Kept as a pure helper (`File` in, `File` out) so the layout stays JVM-testable.
         */
        @JvmStatic
        fun rootFor(cacheDir: File): File =
            File(cacheDir.parentFile ?: cacheDir, ROOT_DIR)

        /**
         * The guest data dir of an installed app, derived from its `base.apk` path:
         * `<root>/data/app/<pkg>/base.apk` -> `<root>/data/user/<uid>/<pkg>`.
         *
         * Used by the launch path, which only knows the APK path it stored for the app.
         */
        @JvmStatic
        fun dataDirFor(apkFile: File, userId: Int, packageName: String): File? {
            val root = rootOf(apkFile, packageName) ?: return null
            return File(File(File(root, DATA_DIR), USER_DIR), "$userId/$packageName")
        }

        /** `data/user_de/<uid>/<pkg>` for the same install, or `null` when the shape differs. */
        @JvmStatic
        fun deDataDirFor(apkFile: File, userId: Int, packageName: String): File? {
            val root = rootOf(apkFile, packageName) ?: return null
            return File(File(File(root, DATA_DIR), DE_USER_DIR), "$userId/$packageName")
        }

        /**
         * The mapped `/storage/emulated/0/Android/data/<pkg>` directory for one virtual user:
         * `<externalRoot>/virtual/<uid>/<pkg>`.
         *
         * [externalRoot] is the host's app-specific external dir, which only a `Context` can
         * resolve — see `VirtualStorage.hostExternalRoot`.
         */
        @JvmStatic
        fun externalDirFor(externalRoot: File, userId: Int, packageName: String): File =
            File(File(externalRoot, VIRTUAL_DIR), "$userId/$packageName")

        /** The mapped `/storage/emulated/0/Android/obb/<pkg>` directory for one virtual user. */
        @JvmStatic
        fun externalObbDirFor(externalRoot: File, userId: Int, packageName: String): File =
            File(File(externalRoot, VIRTUAL_DIR), "$userId/$OBB_DIR/$packageName")

        /**
         * `<root>` of `<root>/data/app/<pkg>/base.apk`, or `null` for any other shape.
         *
         * The shape is validated rather than assumed: an install made by an older build lives in
         * `engine-virtual/<uid>/<pkg>/base.apk`, and deriving a "blackbox" root from that would
         * silently point the guest at an empty data directory instead of its real data.
         */
        private fun rootOf(apkFile: File?, packageName: String): File? {
            val appDir = apkFile?.parentFile ?: return null
            if (appDir.name != packageName) return null
            val appRoot = appDir.parentFile ?: return null
            if (appRoot.name != APP_DIR) return null
            val dataRoot = appRoot.parentFile ?: return null
            if (dataRoot.name != DATA_DIR) return null
            return dataRoot.parentFile
        }

        /** Legacy install root for one user: `<files>/engine-files/engine-virtual/<uid>`. */
        @JvmStatic
        fun legacyUserRoot(filesDir: File, userId: Int): File =
            File(File(File(filesDir, LEGACY_ROOT_DIR), LEGACY_VIRTUAL_DIR), userId.toString())

        private fun userBase(root: File, kind: String): File =
            File(File(root, DATA_DIR), kind)

        private fun requireSafeName(packageName: String): String {
            require(isSafePackageName(packageName)) {
                "Unsafe package name for a virtual directory: $packageName"
            }
            return packageName
        }
    }
}

/**
 * Contents of `data/app/<pkg>/package.conf`.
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
