package io.reclone.engine.api

import android.content.Context

/**
 * The only contract the application layer is allowed to use.
 *
 * Implementations may delegate to a Binder service, native hooks or a process
 * manager; none of those details leak through this interface.
 */
interface VirtualEngine {
    val state: EngineState

    /** Must be called once from the host Application before any other call. */
    fun initialize(context: Context): Boolean

    fun configuration(): EngineConfiguration

    fun updateConfiguration(configuration: EngineConfiguration)

    fun info(): EngineInfo

    fun apps(userId: Int = 0): List<VirtualAppInfo>

    fun find(packageName: String, userId: Int = 0): VirtualAppInfo?

    fun install(source: InstallSource, userId: Int = 0): InstallResult

    fun uninstall(packageName: String, userId: Int = 0): Boolean

    /** Attempts to start a virtual app. Returns an explicit failure when unsupported. */
    fun launch(packageName: String, userId: Int = 0): LaunchResult

    fun stop(packageName: String, userId: Int = 0): Boolean

    fun clearData(packageName: String, userId: Int = 0): Boolean

    /** Process slots currently allocated by the engine (diagnostics / future IPC). */
    fun runningProcesses(): List<String>

    fun addCallback(callback: VirtualEngineCallback)

    fun removeCallback(callback: VirtualEngineCallback)
}

/** All callbacks have default bodies so observers can implement only what they need. */
interface VirtualEngineCallback {
    fun onAppsChanged() {}
    fun onAppStateChanged(packageName: String, status: VirtualAppStatus) {}
    fun onEngineStateChanged(state: EngineState) {}
    fun onConfigurationChanged(configuration: EngineConfiguration) {}
}
