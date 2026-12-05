package io.reclone.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.reclone.engine.api.Capability
import io.reclone.engine.api.EngineConfiguration
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.EngineState
import io.reclone.engine.api.InstallResult
import io.reclone.engine.api.InstallSource
import io.reclone.engine.api.LaunchResult
import io.reclone.engine.api.LaunchStage
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.api.VirtualAppStatus
import io.reclone.engine.api.VirtualEngine
import io.reclone.engine.api.VirtualEngineCallback
import io.reclone.engine.api.VirtualPermission
import io.reclone.engine.compat.AndroidCompat
import io.reclone.engine.compat.CompatPolicy
import io.reclone.engine.compat.DefaultCompatPolicy
import io.reclone.engine.api.DiagnosticsObserver
import io.reclone.engine.diagnostics.Log
import io.reclone.engine.diagnostics.LogStore
import io.reclone.engine.hook.HookManager
import io.reclone.engine.install.VirtualPackageInstaller
import io.reclone.engine.install.VirtualStorage
import io.reclone.engine.ipc.BinderEngineTransport
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestObserver
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.launch.LaunchCoordinator
import io.reclone.engine.launch.LaunchException
import io.reclone.engine.launch.LaunchSessionRegistry
import io.reclone.engine.permission.PermissionManager
import io.reclone.engine.permission.PermissionStore
import io.reclone.engine.permission.permissionStore
import io.reclone.engine.process.BinderProcessAllocator
import io.reclone.engine.process.InMemoryProcessAllocator
import io.reclone.engine.process.ProcessAllocator
import io.reclone.engine.runtime.EngineHostBridge
import io.reclone.engine.runtime.GuestPermissionCoordinator
import io.reclone.engine.ui.LaunchActivity
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Implementation of [VirtualEngine] backed by real guest processes.
 *
 * Responsibilities are split: [VirtualPackageInstaller] owns the on-disk APK copies,
 * [LaunchCoordinator] owns the launch lifecycle, [LaunchSessionRegistry] owns session identity,
 * [PermissionManager] owns permission decisions, and this class is the facade plus persistence.
 * The facade is the only type the application layer sees.
 */
class ReCloneEngine(
    private val compatPolicy: CompatPolicy = DefaultCompatPolicy(),
    private val processAllocator: ProcessAllocator? = null,
    private val transport: EngineTransport = BinderEngineTransport()
) : VirtualEngine {

    private val lock = Any()
    private val apps = LinkedHashMap<String, VirtualAppInfo>()
    private val callbacks = CopyOnWriteArrayList<VirtualEngineCallback>()
    private val sessions = LaunchSessionRegistry()

    private var activeAllocator: ProcessAllocator = InMemoryProcessAllocator()
    private var installer: VirtualPackageInstaller? = null
    private var permissionManager: PermissionManager? = null
    private var permissionStore: PermissionStore? = null
    private var coordinator: LaunchCoordinator? = null
    private var permissionCoordinator: GuestPermissionCoordinator? = null

    private val guestObserver = object : GuestObserver {
        override fun onGuestAttached(info: GuestProcessInfo) {
            coordinator?.onGuestAttached(info)
        }

        override fun onGuestDetached(slotId: Int) {
            coordinator?.onGuestDetached(slotId)
        }
    }

    @Volatile
    private var currentState: EngineState = EngineState.UNINITIALIZED

    private var appContext: Context? = null
    private var configuration = EngineConfiguration()

    override val state: EngineState
        get() = currentState

    /**
     * Recent diagnostics from every process, newest last.
     *
     * Guest processes print into logcat under one tag and this process polls it back, so this is
     * the only way the host can show what happened inside `:guestN` without adb.
     */
    override fun diagnostics(maxLines: Int): String = try {
        Log.readAll(appContext, maxLines)
    } catch (error: Throwable) {
        "diagnostics unavailable: $error"
    }

    override fun clearDiagnostics(): Boolean = try {
        Log.clear(appContext)
        true
    } catch (error: Throwable) {
        Log.e(TAG, "could not clear diagnostics", error)
        false
    }

    /**
     * Streams the host's in-memory buffer to the UI.
     *
     * The store lives in this process, so no IPC is involved here: guest lines were already
     * collected by the logcat poller that runs in this process.
     */
    override fun observeDiagnostics(observer: DiagnosticsObserver): AutoCloseable? = try {
        Log.observe(object : LogStore.Observer {
            override fun onSnapshot(lines: List<String>) = observer.onSnapshot(lines)

            override fun onLine(line: String) = observer.onLine(line)
        })
    } catch (error: Throwable) {
        Log.e(TAG, "could not observe diagnostics", error)
        null
    }

    override fun initialize(context: Context): Boolean {
        if (currentState == EngineState.READY) return true
        if (currentState == EngineState.INITIALIZING) return false
        setState(EngineState.INITIALIZING)
        return try {
            val ctx = context.applicationContext
            appContext = ctx
            if (!transport.start()) throw IllegalStateException("Engine transport unavailable")

            activeAllocator = processAllocator ?: BinderProcessAllocator(ctx, transport)
            installer = VirtualPackageInstaller(ctx)
            val store = permissionStore(ctx)
            permissionStore = store
            val permissions = PermissionManager(ctx, store)
            permissionManager = permissions

            val launchCoordinator = LaunchCoordinator(
                context = ctx,
                allocator = activeAllocator,
                transport = transport,
                sessions = sessions,
                appLookup = ::find,
                grantedLookup = { packageName, userId, requested ->
                    requested.filter {
                        permissions.isGuestGranted(packageName, userId, it)
                    }
                },
                onSessionChanged = ::onSessionChanged
            )
            coordinator = launchCoordinator
            permissionCoordinator = GuestPermissionCoordinator(ctx, permissions, transport, sessions)

            EngineHostBridge.launches = launchCoordinator
            EngineHostBridge.permissions = permissionCoordinator
            EngineHostBridge.guestForSession = { sessionId ->
                sessions.find(sessionId)?.let { session ->
                    if (session.slot < 0) null else transport.guestForSlot(session.slot)
                }
            }

            transport.addObserver(guestObserver)
            loadApps()
            setState(EngineState.READY)
            true
        } catch (error: Throwable) {
            Log.e(TAG, "engine initialization failed", error)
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
        capabilities = compatPolicy.describe(),
        hookStatus = HookManager.status()
    )

    override fun apps(userId: Int): List<VirtualAppInfo> = synchronized(lock) {
        apps.values.filter { it.userId == userId }.sortedBy { it.label.lowercase() }
    }

    override fun users(): List<Int> = synchronized(lock) {
        (apps.values.map { it.userId } + DEFAULT_USER_ID).distinct().sorted()
    }

    override fun find(packageName: String, userId: Int): VirtualAppInfo? = synchronized(lock) {
        apps[key(packageName, userId)]
    }

    override fun install(source: InstallSource, userId: Int): InstallResult {
        if (appContext == null) {
            return InstallResult(false, message = "ReClone engine is not initialized")
        }
        if (currentState != EngineState.READY) {
            return InstallResult(false, message = "ReClone engine is not ready")
        }
        val packageInstaller = installer
            ?: return InstallResult(false, message = "ReClone engine is not ready")

        val outcome = packageInstaller.install(source, userId)
        val prepared = outcome.app
        if (!outcome.success || prepared == null) {
            return InstallResult(false, outcome.app?.packageName, outcome.message)
        }

        val appKey = key(prepared.packageName, userId)
        synchronized(lock) {
            if (apps.containsKey(appKey)) {
                return InstallResult(false, prepared.packageName, "Already added to ReClone")
            }
            apps[appKey] = prepared
            persistApps()
        }
        // A fresh install starts with every declared permission undecided.
        permissionManager?.reset(prepared.packageName, userId)
        callbacks.forEach { it.onAppsChanged() }
        return InstallResult(true, prepared.packageName, outcome.message)
    }

    override fun uninstall(packageName: String, userId: Int): Boolean {
        // The user id is part of the log line on purpose: a per-user uninstall must never look
        // like it removed the app for everybody.
        Log.i(TAG, "uninstall $packageName (user $userId)")
        coordinator?.stopApp(packageName, userId)
        permissionManager?.reset(packageName, userId)
        installer?.remove(packageName, userId)
        val removed = synchronized(lock) {
            val wasRemoved = apps.remove(key(packageName, userId)) != null
            if (wasRemoved) persistApps()
            wasRemoved
        }
        if (removed) callbacks.forEach { it.onAppsChanged() }
        return removed
    }

    override fun launch(packageName: String, userId: Int): LaunchResult {
        val app = find(packageName, userId)
            ?: return LaunchResult(false, "Application is not added to ReClone")
        val context = appContext
            ?: return LaunchResult(false, "ReClone engine is not initialized")
        if (!app.isPrepared) {
            return LaunchResult(false, "This app is not fully prepared. Re-add it to ReClone.")
        }
        return try {
            // The launch screen owns the preparation so it is visible while the guest process
            // boots; starting it here keeps the guest runtime out of the caller's thread.
            context.startActivity(
                Intent(context, LaunchActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(LaunchActivity.EXTRA_PACKAGE_NAME, packageName)
                    putExtra(LaunchActivity.EXTRA_USER_ID, userId)
                    putExtra(LaunchActivity.EXTRA_LABEL, app.label)
                    // Without the APK path the launch screen can only show the generic system
                    // icon, which is why every app looked identical while starting.
                    putExtra(LaunchActivity.EXTRA_APK_PATH, app.virtualApkPath)
                    putExtra(LaunchActivity.EXTRA_ACTIVITY, app.mainActivity)
                }
            )
            LaunchResult(true, "Starting ${app.label}")
        } catch (error: Throwable) {
            Log.e(TAG, "could not open the launch screen", error)
            LaunchResult(false, "Could not open the launch screen")
        }
    }

    override fun prepareLaunch(packageName: String, userId: Int): LaunchResult {
        val launchCoordinator = coordinator
            ?: return LaunchResult(false, "ReClone engine is not initialized")
        if (currentState != EngineState.READY) {
            return LaunchResult(false, "ReClone engine is not ready")
        }
        return try {
            val session = launchCoordinator.prepare(packageName, userId)
            LaunchResult(true, session.message, session.sessionId)
        } catch (error: LaunchException) {
            LaunchResult(false, error.message.orEmpty())
        } catch (error: Throwable) {
            Log.e(TAG, "launch preparation failed", error)
            LaunchResult(false, "The virtual app could not be started")
        }
    }

    override fun cancelLaunch(sessionId: Int): Boolean = coordinator?.cancel(sessionId) ?: false

    override fun activeSessions(): List<io.reclone.engine.api.LaunchSessionInfo> {
        val launchCoordinator = coordinator ?: return emptyList()
        launchCoordinator.sweep()
        return launchCoordinator.activeSessions()
    }

    override fun processes(): List<io.reclone.engine.api.RunningProcessInfo> =
        coordinator?.processes() ?: emptyList()

    override fun permissions(packageName: String, userId: Int): List<VirtualPermission> {
        val app = find(packageName, userId) ?: return emptyList()
        return permissionManager?.describe(app) ?: app.requestedPermissions.map {
            VirtualPermission(it, io.reclone.engine.api.PermissionState.ASK)
        }
    }

    override fun updatePermission(
        packageName: String,
        permission: String,
        granted: Boolean,
        userId: Int
    ): Boolean {
        val app = find(packageName, userId) ?: return false
        if (permission !in app.requestedPermissions) return false
        val manager = permissionManager ?: return false
        // A permission the host does not hold cannot be delegated to a virtual app.
        if (granted && !manager.hostHolds(permission)) return false
        permissionStore?.set(
            packageName,
            userId,
            permission,
            if (granted) {
                io.reclone.engine.api.PermissionState.GRANTED
            } else {
                io.reclone.engine.api.PermissionState.DENIED
            }
        )
        return true
    }

    override fun stop(packageName: String, userId: Int): Boolean {
        val stopped = coordinator?.stopApp(packageName, userId) ?: false
        if (stopped) {
            setStatus(packageName, userId, VirtualAppStatus.INSTALLED)
        }
        return stopped
    }

    override fun clearData(packageName: String, userId: Int): Boolean {
        val app = find(packageName, userId) ?: return false
        Log.i(TAG, "clear data $packageName (user $userId)")
        coordinator?.stopApp(packageName, userId)
        permissionManager?.reset(packageName, userId)
        val cleared = installer?.clearData(packageName, userId) ?: false
        if (!cleared) return false
        setStatus(packageName, userId, VirtualAppStatus.INSTALLED)
        callbacks.forEach { it.onAppStateChanged(app.packageName, VirtualAppStatus.INSTALLED) }
        return true
    }

    override fun runningProcesses(): List<String> = processes().map { process ->
        val pid = if (process.pid > 0) ", pid ${process.pid}" else ""
        "${process.packageName} (user ${process.userId}, ${process.processName}$pid)"
    }

    override fun addCallback(callback: VirtualEngineCallback) {
        callbacks.addIfAbsent(callback)
    }

    override fun removeCallback(callback: VirtualEngineCallback) {
        callbacks.remove(callback)
    }

    private fun onSessionChanged(session: io.reclone.engine.api.LaunchSessionInfo) {
        val status = when (session.stage) {
            LaunchStage.RUNNING -> VirtualAppStatus.RUNNING
            LaunchStage.FAILED -> VirtualAppStatus.ERROR
            LaunchStage.CANCELLED -> VirtualAppStatus.INSTALLED
            else -> VirtualAppStatus.INSTALLED
        }
        if (session.stage == LaunchStage.RUNNING || session.stage == LaunchStage.FAILED) {
            setStatus(session.packageName, session.userId, status)
        }
        callbacks.forEach { it.onLaunchSessionChanged(session) }
    }

    private fun setStatus(packageName: String, userId: Int, status: VirtualAppStatus) {
        val changed = synchronized(lock) {
            val app = apps[key(packageName, userId)] ?: return
            if (app.status == status) return
            apps[key(packageName, userId)] = app.copy(status = status)
            persistApps()
            true
        }
        if (changed) {
            callbacks.forEach { it.onAppStateChanged(packageName, status) }
        }
    }

    private fun setState(state: EngineState) {
        currentState = state
        callbacks.forEach { it.onEngineStateChanged(state) }
    }

    /** Loads the persisted app list, tolerating records written by older builds. */
    private fun loadApps() {
        val stored = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getStringSet(APPS_KEY, emptySet()) ?: return
        synchronized(lock) {
            apps.clear()
            stored.mapNotNull(::deserialize).forEach { apps[key(it.packageName, it.userId)] = it }
        }
        migrateLayouts()
    }

    /**
     * Brings on-disk installs up to the current layout.
     *
     * Two migrations run here, in order:
     *
     * 1. the whole `blackbox/` tree of a pre-rename build moves to `virtual/` (and the guest
     *    external storage that used to live inside it moves into the host's external directory);
     * 2. every stored record is re-pointed at its install, including apps that still sit in the
     *    much older `<files>/engine-files/engine-virtual/<uid>/<pkg>` tree.
     *
     * Without this the stored `virtualApkPath` would keep pointing at a directory that no longer
     * exists and every such app would ask the user to re-add it.
     */
    private fun migrateLayouts() {
        val packageInstaller = installer ?: return
        val context = appContext
        if (context != null) {
            val current = try {
                VirtualStorage.migrateLegacyTree(context)
            } catch (error: Throwable) {
                Log.w(TAG, "storage tree migration failed", error)
                false
            }
            if (!current) {
                Log.w(TAG, "legacy storage could not be fully moved; records are re-homed anyway")
            }
        }
        var changed = false
        synchronized(lock) {
            for ((appKey, app) in apps.entries.toList()) {
                val layout = try {
                    packageInstaller.migrate(app.packageName, app.userId)
                } catch (error: Throwable) {
                    Log.w(TAG, "layout migration failed for ${app.packageName}", error)
                    null
                }
                if (layout == null) continue
                val conf = try {
                    layout.readConf()
                } catch (error: Throwable) {
                    null
                }
                val migrated = app.copy(
                    virtualApkPath = layout.apkFile.absolutePath,
                    mainActivity = app.mainActivity.ifEmpty { conf?.mainActivity.orEmpty() },
                    splitApkPaths = layout.splitFiles().map { it.absolutePath },
                    splitNames = layout.splitNames()
                )
                if (migrated != app) {
                    apps[appKey] = migrated
                    changed = true
                    Log.i(TAG, "re-homed ${app.packageName} at ${migrated.virtualApkPath}")
                }
            }
            if (changed) persistApps()
        }
    }

    /** Called with [lock] held. */
    private fun persistApps() {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        prefs.edit().putStringSet(APPS_KEY, apps.values.map(::serialize).toSet()).apply()
    }

    private fun serialize(app: VirtualAppInfo): String = listOf(
        RECORD_VERSION,
        app.packageName,
        app.label,
        app.versionName,
        app.versionCode.toString(),
        app.sourcePath,
        app.userId.toString(),
        app.installedAt.toString(),
        app.status.name,
        app.virtualApkPath,
        app.mainActivity,
        app.slot.toString(),
        app.requestedPermissions.joinToString(PERMISSION_SEPARATOR),
        app.splitApkPaths.joinToString(SPLIT_SEPARATOR),
        app.splitNames.joinToString(SPLIT_SEPARATOR)
    ).joinToString(FIELD_SEPARATOR) { Uri.encode(it) }

    private fun deserialize(raw: String): VirtualAppInfo? {
        val fields = raw.split(FIELD_SEPARATOR).map { Uri.decode(it) }
        return try {
            when {
                fields.firstOrNull() == RECORD_VERSION -> {
                    if (fields.size < 15) return null
                    VirtualAppInfo(
                        packageName = fields[1],
                        label = fields[2],
                        versionName = fields[3],
                        versionCode = fields[4].toLong(),
                        sourcePath = fields[5],
                        userId = fields[6].toInt(),
                        installedAt = fields[7].toLong(),
                        status = runCatching { VirtualAppStatus.valueOf(fields[8]) }
                            .getOrDefault(VirtualAppStatus.INSTALLED),
                        virtualApkPath = fields[9],
                        mainActivity = fields[10],
                        slot = fields[11].toInt(),
                        requestedPermissions = fields[12]
                            .split(PERMISSION_SEPARATOR)
                            .filter { it.isNotEmpty() },
                        splitApkPaths = fields[13]
                            .split(SPLIT_SEPARATOR)
                            .filter { it.isNotEmpty() },
                        splitNames = fields[14]
                            .split(SPLIT_SEPARATOR)
                            .filter { it.isNotEmpty() }
                    )
                }
                // A record written before split APKs were recorded: keep the app, its splits are
                // picked up from the install directory by migrateLayouts().
                fields.firstOrNull() == LEGACY_RECORD_VERSION -> {
                    if (fields.size < 13) return null
                    VirtualAppInfo(
                        packageName = fields[1],
                        label = fields[2],
                        versionName = fields[3],
                        versionCode = fields[4].toLong(),
                        sourcePath = fields[5],
                        userId = fields[6].toInt(),
                        installedAt = fields[7].toLong(),
                        status = runCatching { VirtualAppStatus.valueOf(fields[8]) }
                            .getOrDefault(VirtualAppStatus.INSTALLED),
                        virtualApkPath = fields[9],
                        mainActivity = fields[10],
                        slot = fields[11].toInt(),
                        requestedPermissions = fields[12]
                            .split(PERMISSION_SEPARATOR)
                            .filter { it.isNotEmpty() }
                    )
                }
                else -> {
                    // Legacy record (8 fields, no version prefix): keep the app, mark it unprepared
                    // so the UI offers a re-add instead of launching an app with no APK copy.
                    if (fields.size != LEGACY_FIELD_COUNT) return null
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
                }
            }
        } catch (error: NumberFormatException) {
            null
        }
    }

    companion object {
        private const val TAG = "ReCloneEngine"

        /** The virtual user every device starts with, mirroring Android's own user 0. */
        private const val DEFAULT_USER_ID = 0
        private const val VERSION_NAME = "0.1.0"
        private const val MIN_SUPPORTED_SDK = 28
        private const val TARGET_SDK = 35
        private const val PREFS_NAME = "reclone_engine"
        private const val APPS_KEY = "virtual_apps"
        private const val FIELD_SEPARATOR = "|"
        private const val PERMISSION_SEPARATOR = ","
        private const val SPLIT_SEPARATOR = ","

        /** Current record: adds split APK paths and names. */
        private const val RECORD_VERSION = "v3"

        /** Split-less record written by earlier builds; still readable. */
        private const val LEGACY_RECORD_VERSION = "v2"
        private const val LEGACY_FIELD_COUNT = 8

        private fun key(packageName: String, userId: Int) = "$userId/$packageName"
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
