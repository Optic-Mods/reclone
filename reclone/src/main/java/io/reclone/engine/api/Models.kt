package io.reclone.engine.api

/** Lifecycle state of an app inside the virtual environment. */
enum class VirtualAppStatus {
    INSTALLED,
    INSTALLING,
    RUNNING,
    ERROR
}

/**
 * An app registered with the virtual environment.
 *
 * [virtualApkPath] points at the engine-owned copy of the APK that guest processes load;
 * [mainActivity] is the component the launcher starts inside the guest process.
 * Permissions are mirrored from the engine's permission store so the UI can render them
 * without knowing about the store.
 */
data class VirtualAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val sourcePath: String,
    val userId: Int = 0,
    val installedAt: Long = System.currentTimeMillis(),
    val status: VirtualAppStatus = VirtualAppStatus.INSTALLED,
    val virtualApkPath: String = "",
    val mainActivity: String = "",
    val requestedPermissions: List<String> = emptyList(),
    val grantedPermissions: List<String> = emptyList(),
    val slot: Int = NO_SLOT,
    /**
     * Split APKs that belong to this app, as absolute paths inside engine storage.
     *
     * A modern Play app is a set (`base` + `config.<abi>` + density + language splits), and the
     * guest cannot resolve its resources or its native libraries from the base APK alone. The
     * order matches [splitNames]; the guest class loader and `AssetManager` get both.
     */
    val splitApkPaths: List<String> = emptyList(),
    /** Split names matching [splitApkPaths], exactly as `ApplicationInfo.splitNames` expects. */
    val splitNames: List<String> = emptyList()
) {
    /** True when the engine holds a usable APK copy for this app. */
    val isPrepared: Boolean get() = virtualApkPath.isNotEmpty() && mainActivity.isNotEmpty()

    companion object {
        const val NO_SLOT = -1
    }
}

/** Where a virtual app comes from. Both sources are resolved by the engine, never by the UI. */
sealed class InstallSource {
    /** Clone an app already installed on the host device. */
    data class HostPackage(val packageName: String) : InstallSource()

    /**
     * Install from a content/file URI pointing at an APK.
     *
     * [splitUris] carries the rest of a split install (`split_config.arm64_v8a.apk`, ...). An
     * install that only provides the base APK is still accepted, but an app that needs a split
     * resource or native library will fail at runtime instead of at install time.
     */
    data class ApkUri(
        val uri: String,
        val splitUris: List<String> = emptyList(),
        /**
         * The OBB expansion of this app (`main.<version>.<pkg>.obb`), when it ships one.
         *
         * An app whose data lives in an expansion file looks installed but dies on the first
         * screen without it, so it is installed into the guest's `Android/obb` subtree instead of
         * being dropped.
         */
        val obbUri: String? = null
    ) : InstallSource()
}

data class InstallResult(
    val success: Boolean,
    val packageName: String? = null,
    val message: String = ""
)

/** Stages reported while a virtual app starts. Mirrors the launch screen's progress. */
enum class LaunchStage {
    /** Session reserved; validating the installed APK and runtime. */
    PREPARING,

    /** Guest process (`:guestN`) is being spawned. */
    STARTING_PROCESS,

    /** Guest process attached and its runtime (class loader, resources, hooks) is coming up. */
    PREPARING_RUNTIME,

    /** Proxy activity handed to the guest process; the guest activity is being created. */
    STARTING_ACTIVITY,

    /** Guest activity is on screen. */
    RUNNING,

    /** Launch failed; [LaunchSessionInfo.message] carries the reason. */
    FAILED,

    /** Launch was cancelled by the user or by an explicit stop. */
    CANCELLED
}

data class LaunchSessionInfo(
    val sessionId: Int,
    val packageName: String,
    val userId: Int,
    val stage: LaunchStage,
    val startedAt: Long = System.currentTimeMillis(),
    val slot: Int = VirtualAppInfo.NO_SLOT,
    val pid: Int = 0,
    val processName: String = "",
    val message: String = ""
)

data class LaunchResult(
    val success: Boolean,
    val message: String = "",
    val sessionId: Int = 0
)

/** A real guest process the engine is currently running. */
data class RunningProcessInfo(
    val packageName: String,
    val userId: Int,
    val slot: Int,
    val pid: Int,
    val processName: String,
    val sessionId: Int
)

enum class PermissionState {
    /** The host holds the permission and the guest may use it. */
    GRANTED,

    /** The user (or the platform) denied it; this denial must be honoured inside the guest. */
    DENIED,

    /** Not decided yet; the guest may ask and the platform dialog will be shown. */
    ASK
}

/** A permission a virtual app declared in its manifest, plus its effective state. */
data class VirtualPermission(
    val name: String,
    val state: PermissionState
) {
    val granted: Boolean get() = state == PermissionState.GRANTED
}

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

/** Result of installing one framework hook in the guest runtime. */
data class HookStatus(
    val name: String,
    val installed: Boolean,
    val detail: String = ""
)

data class EngineInfo(
    val versionName: String,
    val minSupportedSdk: Int,
    val targetSdk: Int,
    val currentSdk: Int,
    val processName: String?,
    val state: EngineState,
    val capabilities: List<Capability>,
    val hookStatus: List<HookStatus> = emptyList()
)

/** Settings that affect how the engine isolates apps. Changes may require an app restart. */
data class EngineConfiguration(
    val isolatedProcesses: Boolean = true,
    val hideRoot: Boolean = true,
    val daemonEnabled: Boolean = false,
    val vpnNetworkMode: Boolean = false,
    val allowScreenshots: Boolean = true
)
