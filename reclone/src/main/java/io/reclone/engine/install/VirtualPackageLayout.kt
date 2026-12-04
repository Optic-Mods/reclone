package io.reclone.engine.install

import java.io.File

/**
 * Engine-owned on-disk layout of one virtual app.
 *
 * Everything the guest process needs lives under the host app's private `files/engine`
 * directory, so a cloned app never reads the other app's real data directory and never
 * writes into the host's own storage.
 *
 * Pure path/IO logic (no Android types) so it can be unit tested on the JVM.
 */
class VirtualPackageLayout(root: File, val userId: Int, val packageName: String) {

    val baseDir: File = File(File(root, VIRTUAL_DIR), userId.toString()).let { userDir ->
        // package names are validated before they reach this class; the extra guard keeps a
        // malformed value from escaping the engine directory.
        File(userDir, requireSafeName(packageName))
    }

    /** The APK copy loaded by the guest class loader. */
    val apkFile: File = File(baseDir, "base.apk")

    val dataDir: File = File(baseDir, "data")
    val filesDir: File = File(baseDir, "files")
    val cacheDir: File = File(baseDir, "cache")
    val databasesDir: File = File(baseDir, "databases")
    val libDir: File = File(baseDir, "lib")

    /** Created before the APK is copied so a half-written install is never loadable. */
    fun directories(): List<File> =
        listOf(baseDir, dataDir, filesDir, cacheDir, databasesDir, libDir)

    fun isInstalled(): Boolean = apkFile.isFile && apkFile.length() > 0L

    fun deleteRecursively(): Boolean = !baseDir.exists() || baseDir.deleteRecursively()

    companion object {
        const val VIRTUAL_DIR = "engine-virtual"

        private val SAFE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")

        fun isSafePackageName(packageName: String): Boolean = SAFE_NAME.matches(packageName)

        private fun requireSafeName(packageName: String): String {
            require(isSafePackageName(packageName)) {
                "Unsafe package name for a virtual directory: $packageName"
            }
            return packageName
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
