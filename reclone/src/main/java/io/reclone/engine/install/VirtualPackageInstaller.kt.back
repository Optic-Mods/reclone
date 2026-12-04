package io.reclone.engine.install

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import io.reclone.engine.api.InstallSource
import io.reclone.engine.api.VirtualAppInfo
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/** Result of preparing an APK for the virtual environment. */
data class InstallOutcome(
    val success: Boolean,
    val app: VirtualAppInfo? = null,
    val message: String = ""
)

/**
 * Copies the APK of a virtual app into engine-owned storage and extracts the metadata the
 * guest runtime needs (launch component, requested permissions, label, version).
 *
 * This replaces the old metadata-only "install": a virtual app is only considered installed
 * once its APK exists under [VirtualPackageLayout.apkFile] and can be parsed again from there.
 * Every failure path removes the partially written directory, so a broken install is never
 * left behind and never becomes launchable.
 */
class VirtualPackageInstaller(private val context: Context) {

    private val root: File by lazy { File(context.filesDir, ROOT_DIR) }

    fun layout(packageName: String, userId: Int): VirtualPackageLayout =
        VirtualPackageLayout(root, userId, packageName)

    fun install(source: InstallSource, userId: Int): InstallOutcome {
        return when (source) {
            is InstallSource.HostPackage -> installHostPackage(source.packageName, userId)
            is InstallSource.ApkUri -> installApkUri(source.uri, userId)
        }
    }

    /** Removes the engine copy of an app. The host app itself is never touched. */
    fun remove(packageName: String, userId: Int): Boolean =
        runCatching { layout(packageName, userId).deleteRecursively() }.getOrDefault(false)

    fun clearData(packageName: String, userId: Int): Boolean {
        val layout = layout(packageName, userId)
        if (!layout.isInstalled()) return false
        val cleared = listOf(layout.dataDir, layout.filesDir, layout.cacheDir, layout.databasesDir)
            .all { directory ->
                (!directory.exists() || directory.deleteRecursively()) &&
                    directory.mkdirs()
            }
        return cleared
    }

    private fun installHostPackage(packageName: String, userId: Int): InstallOutcome {
        if (!VirtualPackageLayout.isSafePackageName(packageName)) {
            return InstallOutcome(false, message = "Invalid package name")
        }
        val info = try {
            context.packageManager.getApplicationInfo(packageName, 0)
        } catch (error: PackageManager.NameNotFoundException) {
            return InstallOutcome(false, message = "Application is not installed on this device")
        }
        val apk = File(info.sourceDir.orEmpty())
        if (!apk.isFile) {
            return InstallOutcome(false, message = "Application APK is not readable")
        }
        val launcher = launcherComponentForInstalledPackage(packageName)
        return copyIntoPlace(packageName, userId, apk, launcher)
    }

    private fun installApkUri(uriString: String, userId: Int): InstallOutcome {
        val uri = Uri.parse(uriString)
        val source = when {
            uri.scheme == null || uri.scheme == "file" -> File(uri.path.orEmpty())
            else -> {
                val temp = File(context.cacheDir, "incoming-${System.nanoTime()}.apk")
                try {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: return InstallOutcome(false, message = "APK could not be opened")
                    stream.use { input ->
                        FileOutputStream(temp).use { output -> input.copyTo(output) }
                    }
                    temp
                } catch (error: Exception) {
                    temp.delete()
                    return InstallOutcome(false, message = "APK could not be read: ${error.message}")
                }
            }
        }
        if (!source.isFile || source.length() == 0L) {
            return InstallOutcome(false, message = "APK file is empty or missing")
        }
        val packageName = readPackageName(source)
            ?: return InstallOutcome(false, message = "File is not a valid APK")
        val outcome = copyIntoPlace(packageName, userId, source, launcher = "")
        if (source.absolutePath.startsWith(context.cacheDir.absolutePath)) {
            source.delete()
        }
        return outcome
    }

    private fun copyIntoPlace(
        packageName: String,
        userId: Int,
        sourceApk: File,
        launcher: String
    ): InstallOutcome {
        if (!VirtualPackageLayout.isSafePackageName(packageName)) {
            return InstallOutcome(false, message = "Invalid package name")
        }
        val metadata = readMetadata(sourceApk, packageName)
            ?: return InstallOutcome(false, message = "APK could not be parsed")
        val abi = AbiSupport.check(apkAbiDirectories(sourceApk), Build.SUPPORTED_ABIS.toList())
        if (abi is AbiSupport.AbiVerdict.Unsupported) {
            return InstallOutcome(
                false,
                message = "APK has no native libraries for this device (${abi.apkAbis.joinToString()})"
            )
        }

        val layout = layout(packageName, userId)
        layout.deleteRecursively()
        if (!layout.directories().all { it.isDirectory || it.mkdirs() }) {
            layout.deleteRecursively()
            return InstallOutcome(false, message = "Could not create virtual storage")
        }
        try {
            sourceApk.inputStream().use { input ->
                FileOutputStream(layout.apkFile).use { output -> input.copyTo(output) }
            }
        } catch (error: Exception) {
            layout.deleteRecursively()
            return InstallOutcome(false, message = "Could not copy APK: ${error.message}")
        }
        // ART refuses to load a dex from a writable file (an injection guard), so the copy must be
        // read-only before the guest class loader can open it. Removing it later still works:
        // deleting a file needs write permission on its directory, not on the file itself.
        if (!layout.apkFile.setReadOnly()) {
            Log.w(TAG, "could not make ${layout.apkFile} read-only; the guest may refuse to load it")
        }
        if (!layout.isInstalled()) {
            layout.deleteRecursively()
            return InstallOutcome(false, message = "APK copy is empty")
        }
        // Re-parse the copy: a truncated copy must not become a launchable app.
        val verified = readMetadata(layout.apkFile, packageName)
        if (verified == null || verified.packageName != packageName) {
            layout.deleteRecursively()
            return InstallOutcome(false, message = "APK copy could not be verified")
        }

        // Native code has to exist as a real file: System.loadLibrary cannot read inside an APK,
        // and the guest class loader gets this directory as its library search path. A failure is
        // not fatal - a pure-Java app needs nothing, and an app that does need it reports the
        // missing library itself instead of being rejected at install time.
        if (abi is AbiSupport.AbiVerdict.Supported) {
            val extracted = extractNativeLibraries(layout, abi.abi)
            Log.i(TAG, "extracted $extracted native libraries for ${abi.abi}")
        }

        val app = VirtualAppInfo(
            packageName = packageName,
            label = metadata.label,
            versionName = metadata.versionName,
            versionCode = metadata.versionCode,
            sourcePath = sourceApk.absolutePath,
            userId = userId,
            virtualApkPath = layout.apkFile.absolutePath,
            mainActivity = launcher.ifEmpty { metadata.launchActivity },
            requestedPermissions = metadata.permissions
        )
        Log.i(TAG, "prepared $packageName (${app.mainActivity}) at ${app.virtualApkPath}")
        return InstallOutcome(true, app, "Added to ReClone")
    }

    /**
     * Copies {@code lib/<abi>/*.so} out of the installed APK into the package's lib directory.
     *
     * @return how many libraries were written
     */
    private fun extractNativeLibraries(layout: VirtualPackageLayout, abi: String): Int {
        var written = 0
        val prefix = "lib/$abi/"
        try {
            ZipFile(layout.apkFile).use { zip ->
                for (entry in zip.entries()) {
                    val name = entry.name
                    if (entry.isDirectory || !name.startsWith(prefix) || !name.endsWith(".so")) {
                        continue
                    }
                    val target = File(layout.libDir, name.substring(prefix.length))
                    // Only a plain file name is taken from the archive, so a crafted entry such as
                    // lib/arm64-v8a/../../x.so cannot be written outside the lib directory.
                    if (target.parentFile != layout.libDir) {
                        continue
                    }
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                    written++
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "could not extract native libraries for $abi", error)
        }
        return written
    }

    private fun launcherComponentForInstalledPackage(packageName: String): String = try {
        context.packageManager.getLaunchIntentForPackage(packageName)
            ?.component
            ?.className
            .orEmpty()
    } catch (error: Exception) {
        ""
    }

    private fun readPackageName(apk: File): String? = runCatching {
        context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName
    }.getOrNull()

    private fun readMetadata(apk: File, fallbackPackageName: String): ArchiveMetadata? {
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS
        val packageInfo: PackageInfo = runCatching {
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
        }.getOrNull() ?: return null
        val applicationInfo: ApplicationInfo = packageInfo.applicationInfo ?: return null
        applicationInfo.sourceDir = apk.absolutePath
        applicationInfo.publicSourceDir = apk.absolutePath

        val candidates = packageInfo.activities
            ?.map { activity ->
                ComponentCandidate(
                    name = activity.name,
                    enabled = activity.enabled,
                    // PackageManager.getPackageArchiveInfo() does not expose intent filters, so
                    // the resolver falls back to its documented name heuristic here. Installed
                    // host apps use getLaunchIntentForPackage() and never rely on this.
                    actions = emptyList(),
                    categories = emptyList()
                )
            }
            .orEmpty()

        return ArchiveMetadata(
            packageName = packageInfo.packageName.ifBlank { fallbackPackageName },
            label = runCatching { context.packageManager.getApplicationLabel(applicationInfo).toString() }
                .getOrDefault(fallbackPackageName),
            versionName = packageInfo.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(packageInfo),
            launchActivity = MainActivityResolver.pick(candidates).orEmpty(),
            permissions = packageInfo.requestedPermissions?.toList().orEmpty()
        )
    }

    private fun apkAbiDirectories(apk: File): Set<String> = runCatching {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("lib/") }
                .mapNotNull { it.split('/').getOrNull(1) }
                .filter { it.isNotBlank() }
                .toSet()
        }
    }.getOrDefault(emptySet())

    private data class ArchiveMetadata(
        val packageName: String,
        val label: String,
        val versionName: String,
        val versionCode: Long,
        val launchActivity: String,
        val permissions: List<String>
    )

    private companion object {
        const val TAG = "VirtualInstall"
        const val ROOT_DIR = "engine-files"
    }
}
