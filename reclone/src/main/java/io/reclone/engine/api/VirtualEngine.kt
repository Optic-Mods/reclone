package io.reclone.engine.api

import android.content.Context

/**
 * The only contract the application layer is allowed to use.
 *
 * Implementations may delegate to Binder services, a guest runtime or a process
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

    /**
     * Virtual users that exist on this device: every user with at least one installed app, plus
     * user 0. The UI renders its user switcher from this, so it never offers an empty user that
     * has nothing installed and never hides a user that does.
     */
    fun users(): List<Int> = listOf(0)

    fun find(packageName: String, userId: Int = 0): VirtualAppInfo?

    fun install(source: InstallSource, userId: Int = 0): InstallResult

    fun uninstall(packageName: String, userId: Int = 0): Boolean

    /**
     * Starts a virtual app. The engine shows its own launch screen, prepares the guest
     * process and then hands over to the guest activity, so this returns as soon as the
     * launch session exists.
     */
    fun launch(packageName: String, userId: Int = 0): LaunchResult

    /**
     * Reserves a launch session and spawns the guest process without showing the launch
     * screen. Used by the engine's launch activity; host apps should call [launch].
     */
    fun prepareLaunch(packageName: String, userId: Int = 0): LaunchResult

    /** Cancels a pending launch and stops a guest process that was only starting up. */
    fun cancelLaunch(sessionId: Int): Boolean

    /** Live launch sessions, newest last. */
    fun activeSessions(): List<LaunchSessionInfo>

    /** Real guest processes with their pid and `:guestN` process name. */
    fun processes(): List<RunningProcessInfo>

    /** Permissions declared by a virtual app together with their effective state. */
    fun permissions(packageName: String, userId: Int = 0): List<VirtualPermission>

    /** Records a user decision for one virtual permission. Returns false for unknown permissions. */
    fun updatePermission(
        packageName: String,
        permission: String,
        granted: Boolean,
        userId: Int = 0
    ): Boolean

    fun stop(packageName: String, userId: Int = 0): Boolean

    fun clearData(packageName: String, userId: Int = 0): Boolean

    /** Process slots currently allocated by the engine (diagnostics). */
    fun runningProcesses(): List<String>

    /**
     * Recent diagnostics from every process, newest last.
     *
     * The host has no adb in the target setup, so this is how engine and guest-process failures
     * become visible: the Debug tab renders it and lets the user copy or share it.
     */
    fun diagnostics(maxLines: Int = 2000): String

    /** Empties the in-memory log buffer. Returns false when it could not be cleared. */
    fun clearDiagnostics(): Boolean

    /**
     * Streams diagnostics: the backlog immediately, then every new line, until the returned
     * handle is closed (or null when diagnostics are unavailable).
     *
     * Lines from guest processes arrive over a loopback channel and are merged into the same
     * timeline, so the Debug tab shows every process without polling a file. Observers may be
     * called from a socket reader thread; they must be cheap and thread-safe.
     */
    fun observeDiagnostics(observer: DiagnosticsObserver): AutoCloseable?

    fun addCallback(callback: VirtualEngineCallback)

    fun removeCallback(callback: VirtualEngineCallback)
}

/**
 * Receives diagnostics as they happen, instead of re-reading the whole log on a timer.
 *
 * [onSnapshot] is delivered once on subscribe and again after [VirtualEngine.clearDiagnostics],
 * so a subscriber can replace its buffer without diffing.
 */
interface DiagnosticsObserver {
    fun onSnapshot(lines: List<String>)

    fun onLine(line: String)
}

/** All callbacks have default bodies so observers can implement only what they need. */
interface VirtualEngineCallback {
    fun onAppsChanged() {}
    fun onAppStateChanged(packageName: String, status: VirtualAppStatus) {}
    fun onEngineStateChanged(state: EngineState) {}
    fun onConfigurationChanged(configuration: EngineConfiguration) {}

    /** Fired for every launch stage change so the UI can reflect the real guest state. */
    fun onLaunchSessionChanged(session: LaunchSessionInfo) {}
}
