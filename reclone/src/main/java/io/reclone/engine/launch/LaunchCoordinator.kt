package io.reclone.engine.launch

import android.content.Context
import io.reclone.engine.api.LaunchSessionInfo
import io.reclone.engine.api.LaunchStage
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.diagnostics.Log
import io.reclone.engine.install.VirtualStorage
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.process.ProcessAllocator
import io.reclone.engine.virtual.VirtualComponentCatalog
import java.io.File

/** Raised when a launch cannot even be prepared; the message is shown on the launch screen. */
class LaunchException(message: String) : Exception(message)

/**
 * Orchestrates one launch from the host side.
 *
 * Sequence: validate the installed copy → reserve a session (one per app) → allocate a real
 * `:guestN` process and hand it the launch payload → wait for the guest to attach → wait for
 * the guest to report that its activity is up. Every failure path releases the slot, so a
 * failed launch cannot leak a process or block the pool.
 *
 * The coordinator owns no UI: [onSessionChanged] lets the engine fan out to observers, and the
 * launch activity renders whatever stage the coordinator reports.
 */
class LaunchCoordinator(
    private val context: Context,
    private val allocator: ProcessAllocator,
    private val transport: EngineTransport,
    private val sessions: LaunchSessionRegistry,
    private val appLookup: (String, Int) -> VirtualAppInfo?,
    /**
     * Permissions already granted to a virtual app, resolved by the host.
     *
     * Kept as a lambda so the launch pipeline stays independent of the permission package; the
     * engine wires it to [io.reclone.engine.permission.PermissionManager].
     */
    private val grantedLookup: (String, Int, List<String>) -> List<String> = { _, _, _ ->
        emptyList()
    },
    private val onSessionChanged: (LaunchSessionInfo) -> Unit
) {

    /** Reserves the session and starts the guest process. */
    fun prepare(packageName: String, userId: Int): LaunchSessionInfo {
        val app = appLookup(packageName, userId)
            ?: throw LaunchException("Application is not added to ReClone")
        if (!app.isPrepared) {
            throw LaunchException("This app is not fully prepared. Re-add it to ReClone.")
        }
        if (!File(app.virtualApkPath).isFile) {
            throw LaunchException("The virtual APK copy is missing. Re-add this app.")
        }

        val existing = sessions.findForPackage(packageName, userId)
        if (existing != null && !existing.isTerminal) {
            // A launch is already in flight; reuse it instead of forking a second process.
            return existing.snapshot()
        }

        val session = sessions.reserve(packageName, userId, java.util.UUID.randomUUID().toString())
        publish(session.id, LaunchStage.PREPARING)

        val spec = LaunchSpec.from(
            session,
            app,
            slot = -1,
            processName = "",
            grantedPermissions = grantedFor(app),
            externalRoot = VirtualStorage.hostExternalRoot(context)
        )
        val slot = allocator.allocate(packageName, userId, spec)
        if (slot == null) {
            fail(session.id, "No free virtual process slot. Stop a running app and retry.")
            throw LaunchException("No free virtual process slot")
        }
        if (slot.index < 0) {
            fail(session.id, "This engine build cannot start guest processes.")
            throw LaunchException("Guest processes are unavailable")
        }

        val registrySlot = slot.id.removePrefix("slot-").toIntOrNull() ?: -1
        sessions.attachProcess(session.id, registrySlot, 0, slot.processName)
        val info = publish(session.id, LaunchStage.STARTING_PROCESS)
        // Logcat is shared: the virtualized app's own lines are only collected once its tag is
        // handed to the logger, so an app that logs under its package name shows up in the Debug
        // tab from the first launch on. Arbitrary tags are added with Log.watchTag().
        Log.watchTag(packageName)
        Log.i(TAG, "launch ${session.id} $packageName -> ${slot.processName}")
        return info
    }

    /**
     * Waits until the guest process has bootstrapped its runtime.
     *
     * <p>The proxy activity must not be started before this. The launch rewrite runs inside the
     * guest process and is a no-op while the runtime is down, and the slot is not registered with
     * the host yet either, so starting early either fails outright or produces an activity that
     * finishes instantly.
     *
     * @return {@code true} when the runtime is up; {@code false} on failure, cancellation or
     *         timeout, in which case the caller still opens the activity so it can report why
     */
    fun awaitRuntimeReady(packageName: String, userId: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val session = sessions.findForPackage(packageName, userId) ?: return false
            when (session.stage) {
                LaunchStage.FAILED, LaunchStage.CANCELLED -> return false
                LaunchStage.PREPARING_RUNTIME,
                LaunchStage.STARTING_ACTIVITY,
                LaunchStage.RUNNING -> return true
                else -> Unit
            }
            try {
                Thread.sleep(READY_POLL_MS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        Log.w(TAG, "guest runtime did not report ready within ${timeoutMs}ms")
        return false
    }

    /** Guest attached: its runtime is being prepared before the activity is created. */
    fun onGuestAttached(info: GuestProcessInfo) {
        val session = sessions.findForPackage(info.packageName, info.userId) ?: return
        if (session.isTerminal) return
        sessions.attachProcess(session.id, info.slotId, info.pid, info.processName)
        publish(session.id, LaunchStage.PREPARING_RUNTIME)
    }

    /** The guest created its activity (or failed while doing so). */
    fun onLaunchResult(sessionId: Int, success: Boolean, message: String) {
        if (success) {
            publish(sessionId, LaunchStage.RUNNING)
        } else {
            fail(sessionId, message.ifEmpty { "The virtual app could not start" })
        }
    }

    /** The guest process died. A running app simply exited; a starting app failed. */
    fun onGuestDetached(slotId: Int) {
        val session = sessions.all()
            .firstOrNull { it.slot == slotId && it.stage != LaunchStage.FAILED && it.stage != LaunchStage.CANCELLED }
            ?: return
        if (session.stage == LaunchStage.RUNNING) {
            sessions.updateStage(session.sessionId, LaunchStage.CANCELLED, "The app was closed")
        } else {
            // The stage at death is the only host-side hint of how far the guest got; the reason is
            // in the guest's own lines and, since crash reports are collected, in the platform's.
            Log.w(TAG, "guest slot $slotId died during ${session.stage}"
                    + " (pid ${session.pid}, session ${session.sessionId})")
            fail(session.sessionId, "The virtual process stopped unexpectedly")
        }
        sessions.find(session.sessionId)?.let { onSessionChanged(it.snapshot()) }
    }

    fun cancel(sessionId: Int): Boolean {
        val session = sessions.find(sessionId) ?: return false
        if (session.isTerminal) return false
        sessions.updateStage(sessionId, LaunchStage.CANCELLED, "Launch cancelled")
        notifyGuest(sessionId, "Launch cancelled")
        releaseSlot(session.slot)
        onSessionChanged(session.snapshot())
        return true
    }

    /** Fails launches that never reached a terminal stage, releasing their processes. */
    fun sweep() {
        sessions.stale(STALE_TIMEOUT_MS).forEach { info ->
            val session = sessions.find(info.sessionId) ?: return@forEach
            if (session.isTerminal) return@forEach
            // Only a launch that never reached RUNNING can be "late". A running app stops
            // updating its stage, so it looks stale forever — and this method is called from
            // activeSessions(), which the app list polls. Every running guest older than the
            // timeout was therefore failed, and failing releases the slot, which calls
            // stopService() on the guest's process service and kills the app. That is what made
            // an app die as soon as the user returned to ReClone (minimising the guest).
            if (session.stage == LaunchStage.RUNNING) return@forEach
            fail(session.id, "The virtual app did not start in time")
        }
        sessions.pruneTerminal(TERMINAL_RETENTION_MS)
    }

    /** Stops every session of an app (uninstall, stop, clear data). */
    fun stopApp(packageName: String, userId: Int): Boolean {
        val affected = sessions.all().filter {
            it.packageName == packageName && it.userId == userId
        }
        affected.forEach { info ->
            sessions.find(info.sessionId)?.let { session ->
                if (!session.isTerminal) {
                    sessions.updateStage(session.id, LaunchStage.CANCELLED, "Stopped")
                    onSessionChanged(session.snapshot())
                }
            }
        }
        val released = allocator.releaseAll(packageName, userId)
        return released > 0 || affected.isNotEmpty()
    }

    fun activeSessions(): List<LaunchSessionInfo> = sessions.all()

    fun processes(): List<io.reclone.engine.api.RunningProcessInfo> =
        allocator.allocated().map { slot ->
            val session = sessions.all().firstOrNull { it.slot == slot.id.removePrefix("slot-").toIntOrNull() }
            io.reclone.engine.api.RunningProcessInfo(
                packageName = slot.packageName,
                userId = slot.userId,
                slot = slot.index,
                pid = session?.pid ?: 0,
                processName = slot.processName,
                sessionId = session?.sessionId ?: 0
            )
        }

    private fun fail(sessionId: Int, message: String) {
        val session = sessions.find(sessionId) ?: return
        sessions.updateStage(sessionId, LaunchStage.FAILED, message)
        releaseSlot(session.slot)
        onSessionChanged(session.snapshot())
        Log.w(TAG, "launch $sessionId failed: $message")
    }

    private fun releaseSlot(registrySlot: Int) {
        if (registrySlot < 0) return
        runCatching { allocator.release("slot-$registrySlot") }
    }

    /**
     * Permissions the user already granted to this app, so the guest can start with them.
     *
     * A failure here must never block a launch: an empty list only means the guest re-asks on
     * first use instead of starting with its previous answers.
     */
    private fun grantedFor(app: VirtualAppInfo): List<String> = try {
        grantedLookup(app.packageName, app.userId, app.requestedPermissions)
    } catch (error: Throwable) {
        Log.w(TAG, "could not resolve granted permissions", error)
        emptyList()
    }

    private fun notifyGuest(sessionId: Int, reason: String) {
        val session = sessions.find(sessionId) ?: return
        if (session.slot < 0) return
        runCatching {
            transport.guestForSlot(session.slot)?.onSessionCancelled(sessionId, reason)
        }
    }

    private fun publish(sessionId: Int, stage: LaunchStage, message: String = ""): LaunchSessionInfo {
        val info = sessions.updateStage(sessionId, stage, message)
            ?: sessions.find(sessionId)!!.snapshot()
        onSessionChanged(info)
        return info
    }

    private companion object {
        const val TAG = "ReCloneLaunch"
        const val STALE_TIMEOUT_MS = 30_000L
        const val TERMINAL_RETENTION_MS = 60_000L

        /** How often {@link awaitRuntimeReady} re-reads the session stage. */
        const val READY_POLL_MS = 50L

        /** Exposed for diagnostics: how many guest processes this build can run at once. */
        val poolSize: Int get() = VirtualComponentCatalog.slotCount
    }
}
