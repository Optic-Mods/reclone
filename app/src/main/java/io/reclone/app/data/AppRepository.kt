package io.reclone.app.data

import android.net.Uri
import io.reclone.engine.api.DiagnosticsObserver
import io.reclone.engine.api.EngineConfiguration
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.InstallResult
import io.reclone.engine.api.InstallSource
import io.reclone.engine.api.LaunchResult
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.api.VirtualEngine

/**
 * The only application-side wrapper around [VirtualEngine].
 * Activities and fragments never touch engine internals directly.
 */
class AppRepository(private val engine: VirtualEngine) {
    fun apps(userId: Int = 0): List<VirtualAppInfo> = engine.apps(userId)

    fun installHostApp(packageName: String, userId: Int = 0): InstallResult =
        engine.install(InstallSource.HostPackage(packageName), userId)

    fun installApk(uri: Uri, userId: Int = 0): InstallResult =
        engine.install(InstallSource.ApkUri(uri.toString()), userId)

    fun uninstall(packageName: String, userId: Int = 0): Boolean =
        engine.uninstall(packageName, userId)

    fun launch(packageName: String, userId: Int = 0): LaunchResult =
        engine.launch(packageName, userId)

    fun stop(packageName: String, userId: Int = 0): Boolean = engine.stop(packageName, userId)

    fun clearData(packageName: String, userId: Int = 0): Boolean =
        engine.clearData(packageName, userId)

    fun info(): EngineInfo = engine.info()

    /** Engine + guest-process log text for the Debug tab. */
    fun diagnostics(maxLines: Int = 2000): String = engine.diagnostics(maxLines)

    /** Streams engine + guest diagnostics instead of re-reading them on a timer. */
    fun observeDiagnostics(observer: DiagnosticsObserver): AutoCloseable? =
        engine.observeDiagnostics(observer)

    fun clearDiagnostics(): Boolean = engine.clearDiagnostics()

    fun configuration(): EngineConfiguration = engine.configuration()

    fun updateConfiguration(configuration: EngineConfiguration) =
        engine.updateConfiguration(configuration)
}
