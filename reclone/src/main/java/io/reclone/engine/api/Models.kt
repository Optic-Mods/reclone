package io.reclone.engine.api

/** Lifecycle state of an app inside the virtual environment. */
enum class VirtualAppStatus {
    INSTALLED,
    INSTALLING,
    RUNNING,
    ERROR
}

/** An app registered with the virtual environment. */
data class VirtualAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val sourcePath: String,
    val userId: Int = 0,
    val installedAt: Long = System.currentTimeMillis(),
    val status: VirtualAppStatus = VirtualAppStatus.INSTALLED
)

/** Where a virtual app comes from. Both sources are resolved by the engine, never by the UI. */
sealed class InstallSource {
    /** Clone an app already installed on the host device. */
    data class HostPackage(val packageName: String) : InstallSource()

    /** Install from a content/file URI pointing at an APK. */
    data class ApkUri(val uri: String) : InstallSource()
}

data class InstallResult(
    val success: Boolean,
    val packageName: String? = null,
    val message: String = ""
)

data class LaunchResult(
    val success: Boolean,
    val message: String = ""
)

enum class EngineState {
    UNINITIALIZED,
    INITIALIZING,
    READY,
    FAILED
}

/** A single version-dependent capability, reported to the UI for diagnostics. */
data class Capability(
    val name: String,
    val available: Boolean,
    val detail: String
)

data class EngineInfo(
    val versionName: String,
    val minSupportedSdk: Int,
    val targetSdk: Int,
    val currentSdk: Int,
    val processName: String?,
    val state: EngineState,
    val capabilities: List<Capability>
)

/** Settings that affect how the engine isolates apps. Changes may require an app restart. */
data class EngineConfiguration(
    val isolatedProcesses: Boolean = true,
    val hideRoot: Boolean = true,
    val daemonEnabled: Boolean = false,
    val vpnNetworkMode: Boolean = false,
    val allowScreenshots: Boolean = true
)
