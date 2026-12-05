package io.reclone.app.data

import android.content.SharedPreferences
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
 *
 * Every call carries a virtual user id, because one device can host several independent virtual
 * users (a work profile, a second account, a sandbox for a risky app). [activeUserId] is the user
 * the UI currently acts as; passing an explicit id still works for anything that needs to address
 * another user, and nothing here assumes user 0 any more.
 */
class AppRepository(
    private val engine: VirtualEngine,
    private val preferences: SharedPreferences? = null
) {

    /**
     * The virtual user the UI acts as.
     *
     * Persisted when a [SharedPreferences] is supplied, so the user does not have to pick their
     * profile again after every restart. Defaults to [DEFAULT_USER_ID] so a fresh install behaves
     * exactly as before.
     */
    var activeUserId: Int
        get() = preferences?.getInt(KEY_ACTIVE_USER, DEFAULT_USER_ID) ?: inMemoryUserId
        set(value) {
            inMemoryUserId = value
            preferences?.edit()?.putInt(KEY_ACTIVE_USER, value)?.apply()
        }

    /** Used when no [SharedPreferences] was supplied. */
    private var inMemoryUserId: Int = DEFAULT_USER_ID

    /** Virtual users that exist, newest last; the switcher renders exactly this list. */
    fun users(): List<Int> = engine.users()

    fun apps(userId: Int = activeUserId): List<VirtualAppInfo> = engine.apps(userId)

    fun installHostApp(packageName: String, userId: Int = activeUserId): InstallResult =
        engine.install(InstallSource.HostPackage(packageName), userId)

    fun installApk(uri: Uri, userId: Int = activeUserId): InstallResult =
        engine.install(InstallSource.ApkUri(uri.toString()), userId)

    fun uninstall(packageName: String, userId: Int = activeUserId): Boolean =
        engine.uninstall(packageName, userId)

    fun launch(packageName: String, userId: Int = activeUserId): LaunchResult =
        engine.launch(packageName, userId)

    fun stop(packageName: String, userId: Int = activeUserId): Boolean =
        engine.stop(packageName, userId)

    fun clearData(packageName: String, userId: Int = activeUserId): Boolean =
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

    companion object {
        /** The virtual user a device starts with, mirroring Android's own user 0. */
        const val DEFAULT_USER_ID = 0

        private const val KEY_ACTIVE_USER = "active_virtual_user"
    }
}
