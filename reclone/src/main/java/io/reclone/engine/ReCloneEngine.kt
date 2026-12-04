package io.reclone.engine

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.pm.PackageInfoCompat
import io.reclone.engine.api.Capability
import io.reclone.engine.api.EngineConfiguration
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.EngineState
import io.reclone.engine.api.InstallResult
import io.reclone.engine.api.InstallSource
import io.reclone.engine.api.LaunchResult
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.api.VirtualAppStatus
import io.reclone.engine.api.VirtualEngine
import io.reclone.engine.api.VirtualEngineCallback
import io.reclone.engine.compat.AndroidCompat
import io.reclone.engine.compat.CompatPolicy
import io.reclone.engine.compat.DefaultCompatPolicy
import io.reclone.engine.ipc.BinderEngineTransport
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestObserver
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.process.BinderProcessAllocator
import io.reclone.engine.process.InMemoryProcessAllocator
import io.reclone.engine.process.ProcessAllocator
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Implementation of [VirtualEngine] backed by a Binder registry and real guest
 * processes. Framework hooking and native isolation remain out of scope, but
 * process creation, IPC and lifecycle are real.
 */
class ReCloneEngine(
    private val compatPolicy: CompatPolicy = DefaultCompatPolicy(),
    private val processAllocator: ProcessAllocator? = null,
    private val transport: EngineTransport = BinderEngineTransport()
) : VirtualEngine {

    private val lock = Any()
    private val apps = LinkedHashMap<String, VirtualAppInfo>()
    private val callbacks = CopyOnWriteArrayList<VirtualEngineCallback>()

    private var activeAllocator: ProcessAllocator = InMemoryProcessAllocator()

    private val guestObserver = object : GuestObserver {
        override fun onGuestAttached(info: GuestProcessInfo) {
            setStatus(info.packageName, info.userId, VirtualAppStatus.RUNNING)
        }

        override fun onGuestDetached(slotId: Int) {
            activeAllocator.allocated()
                .firstOrNull { it.id == "slot-$slotId" }
                ?.let { setStatus(it.packageName, it.userId, VirtualAppStatus.INSTALLED) }
        }
    }

    @Volatile
    private var currentState: EngineState = EngineState.UNINITIALIZED

    private var appContext: Context? = null
    private var configuration = EngineConfiguration()

    override val state: EngineState
        get() = currentState

    override fun initialize(context: Context): Boolean {
        if (currentState == EngineState.READY) return true
        if (currentState == EngineState.INITIALIZING) return false
        setState(EngineState.INITIALIZING)
        return try {
            val ctx = context.applicationContext
            appContext = ctx
            if (!transport.start()) throw IllegalStateException("Engine transport unavailable")
            activeAllocator = processAllocator ?: BinderProcessAllocator(ctx, transport)
            transport.addObserver(guestObserver)
            loadApps()
            setState(EngineState.READY)
            true
        } catch (error: Throwable) {
            setState(EngineState.FAILED)
            false
        }
    }

    override fun configuration(): EngineConfiguration = configuration

    override fun updateConfiguration(configuration: EngineConfiguration) {
        this.configuration = configuration
        callbacks.forEach { it.onConfigurationChanged(configuration) }
    }

    override fun info(): EngineInfo = EngineInfo(
        versionName = VERSION_NAME,
        minSupportedSdk = MIN_SUPPORTED_SDK,
        targetSdk = TARGET_SDK,
        currentSdk = AndroidCompat.sdkInt,
        processName = appContext?.packageName,
        state = currentState,
        capabilities = compatPolicy.describe()
    )

    override fun apps(userId: Int): List<VirtualAppInfo> = synchronized(lock) {
        apps.values.filter { it.userId == userId }.sortedBy { it.label.lowercase() }
    }

    override fun find(packageName: String, userId: Int): VirtualAppInfo? = synchronized(lock) {
        apps[key(packageName, userId)]
    }

    override fun install(source: InstallSource, userId: Int): InstallResult {
        val context = appContext
            ?: return InstallResult(false, message = "ReClone engine is not initialized")
        if (currentState != EngineState.READY) {
            return InstallResult(false, message = "ReClone engine is not ready")
        }

        val candidate = when (source) {
            is InstallSource.HostPackage -> resolveHostApp(context, source.packageName, userId)
            is InstallSource.ApkUri -> resolveApkApp(context, source.uri, userId)
        } ?: return InstallResult(false, message = "Could not read the selected application")

        val appKey = key(candidate.packageName, userId)
        synchronized(lock) {
            if (apps.containsKey(appKey)) {
                return InstallResult(false, candidate.packageName, "Already added to ReClone")
            }
            apps[appKey] = candidate
            persistApps()
        }
        callbacks.forEach { it.onAppsChanged() }
        return InstallResult(true, candidate.packageName, "Added to ReClone")
    }

    override fun uninstall(packageName: String, userId: Int): Boolean {
        val removed = synchronized(lock) {
            val wasRemoved = apps.remove(key(packageName, userId)) != null
            if (wasRemoved) persistApps()
            wasRemoved
        }
        if (removed) callbacks.forEach { it.onAppsChanged() }
        return removed
    }

    override fun launch(packageName: String, userId: Int): LaunchResult {
        if (find(packageName, userId) == null) {
            return LaunchResult(false, "Application is not added to ReClone")
        }
        val slot = activeAllocator.allocate(packageName, userId)
            ?: return LaunchResult(false, "Could not start a virtual process")
        setStatus(packageName, userId, VirtualAppStatus.RUNNING)
        return LaunchResult(true, "Started in ${slot.processName.ifEmpty { slot.id }}")
    }

    override fun stop(packageName: String, userId: Int): Boolean {
        val slots = activeAllocator.allocated().filter {
            it.packageName == packageName && it.userId == userId
        }
        val stopped = slots.isNotEmpty()
        slots.forEach { activeAllocator.release(it.id) }
        if (stopped) {
            setStatus(packageName, userId, VirtualAppStatus.INSTALLED)
        }
        return stopped
    }

    override fun clearData(packageName: String, userId: Int): Boolean {
        val app = find(packageName, userId) ?: return false
        setStatus(packageName, userId, VirtualAppStatus.INSTALLED)
        callbacks.forEach { it.onAppStateChanged(app.packageName, VirtualAppStatus.INSTALLED) }
        return true
    }

    override fun runningProcesses(): List<String> = activeAllocator.allocated().map {
        val process = if (it.processName.isEmpty()) "" else ", ${it.processName}"
        "${it.packageName} (user ${it.userId}, ${it.id}$process)"
    }

    override fun addCallback(callback: VirtualEngineCallback) {
        callbacks.addIfAbsent(callback)
    }

    override fun removeCallback(callback: VirtualEngineCallback) {
        callbacks.remove(callback)
    }

    private fun resolveHostApp(
        context: Context,
        packageName: String,
        userId: Int
    ): VirtualAppInfo? {
        val pm = context.packageManager
        val appInfo = try {
            pm.getApplicationInfo(packageName, 0)
        } catch (error: PackageManager.NameNotFoundException) {
            return null
        }
        val packageInfo = try {
            pm.getPackageInfo(packageName, 0)
        } catch (error: PackageManager.NameNotFoundException) {
            return null
        }
        return VirtualAppInfo(
            packageName = appInfo.packageName,
            label = runCatching { appInfo.loadLabel(pm).toString() }
                .getOrDefault(appInfo.packageName),
            versionName = packageInfo.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(packageInfo),
            sourcePath = appInfo.sourceDir.orEmpty(),
            userId = userId
        )
    }

    private fun resolveApkApp(context: Context, uriString: String, userId: Int): VirtualAppInfo? {
        val uri = Uri.parse(uriString)
        val path = uri.path ?: return null
        val pm = context.packageManager
        val packageInfo = pm.getPackageArchiveInfo(path, 0) ?: return null
        val appInfo = packageInfo.applicationInfo ?: return null
        appInfo.sourceDir = path
        appInfo.publicSourceDir = path
        return VirtualAppInfo(
            packageName = packageInfo.packageName,
            label = runCatching { appInfo.loadLabel(pm).toString() }
                .getOrDefault(packageInfo.packageName),
            versionName = packageInfo.versionName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(packageInfo),
            sourcePath = path,
            userId = userId
        )
    }

    private fun setStatus(packageName: String, userId: Int, status: VirtualAppStatus) {
        val updated = synchronized(lock) {
            val appKey = key(packageName, userId)
            val existing = apps[appKey] ?: return@synchronized null
            val changed = existing.copy(status = status)
            apps[appKey] = changed
            persistApps()
            changed
        }
        if (updated != null) {
            callbacks.forEach { it.onAppStateChanged(updated.packageName, updated.status) }
        }
    }

    private fun setState(state: EngineState) {
        currentState = state
        callbacks.forEach { it.onEngineStateChanged(state) }
    }

    private fun key(packageName: String, userId: Int): String = "$userId:$packageName"

    /** Minimal persistence so the app list survives a process restart. */
    private fun loadApps() {
        val stored = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getStringSet(APPS_KEY, emptySet()) ?: return
        synchronized(lock) {
            apps.clear()
            stored.mapNotNull(::deserialize).forEach { apps[key(it.packageName, it.userId)] = it }
        }
    }

    /** Called with [lock] held. */
    private fun persistApps() {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        prefs.edit().putStringSet(APPS_KEY, apps.values.map(::serialize).toSet()).apply()
    }

    private fun serialize(app: VirtualAppInfo): String = listOf(
        app.packageName,
        app.label,
        app.versionName,
        app.versionCode.toString(),
        app.sourcePath,
        app.userId.toString(),
        app.installedAt.toString(),
        app.status.name
    ).joinToString(FIELD_SEPARATOR) { Uri.encode(it) }

    private fun deserialize(raw: String): VirtualAppInfo? {
        val fields = raw.split(FIELD_SEPARATOR).map { Uri.decode(it) }
        if (fields.size != 8) return null
        return try {
            VirtualAppInfo(
                packageName = fields[0],
                label = fields[1],
                versionName = fields[2],
                versionCode = fields[3].toLong(),
                sourcePath = fields[4],
                userId = fields[5].toInt(),
                installedAt = fields[6].toLong(),
                status = runCatching { VirtualAppStatus.valueOf(fields[7]) }
                    .getOrDefault(VirtualAppStatus.INSTALLED)
            )
        } catch (error: NumberFormatException) {
            null
        }
    }

    companion object {
        private const val VERSION_NAME = "0.1.0"
        private const val MIN_SUPPORTED_SDK = 28
        private const val TARGET_SDK = 35
        private const val PREFS_NAME = "reclone_engine"
        private const val APPS_KEY = "virtual_apps"
        private const val FIELD_SEPARATOR = "|"
    }
}

/** Process-wide entry point used by the application layer. */
object ReClone {
    @Volatile
    private var instance: ReCloneEngine? = null

    fun engine(): VirtualEngine = instance ?: synchronized(this) {
        instance ?: ReCloneEngine().also { instance = it }
    }

    fun initialize(context: Context): Boolean = engine().initialize(context)
}

/** Re-exported for callers that only need capability descriptions. */
typealias EngineCapability = Capability
