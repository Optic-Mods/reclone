package io.reclone.engine.launch

import io.reclone.engine.api.LaunchSessionInfo
import io.reclone.engine.api.LaunchStage
import io.reclone.engine.api.VirtualAppInfo

/**
 * Host-side registry of launch sessions.
 *
 * One session per `(package, userId)`: launching an app that is already starting returns the
 * existing session instead of spawning a second guest process. Sessions carry the slot and
 * token the guest process must present, plus the current stage the launch screen renders.
 *
 * Deliberately free of Android types so the lifecycle rules (reuse, expiry, cancellation,
 * stale-session cleanup after a crash) are unit-testable on the JVM.
 */
class LaunchSessionRegistry(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    /** Mutable session record; [snapshot] exposes the immutable API type. */
    class Session internal constructor(
        val id: Int,
        val packageName: String,
        val userId: Int,
        val token: String,
        val startedAt: Long
    ) {
        var stage: LaunchStage = LaunchStage.PREPARING
            internal set
        var slot: Int = VirtualAppInfo.NO_SLOT
            internal set
        var pid: Int = 0
            internal set
        var processName: String = ""
            internal set
        var message: String = ""
            internal set
        var updatedAt: Long = startedAt
            internal set

        val isTerminal: Boolean
            get() = stage == LaunchStage.RUNNING ||
                stage == LaunchStage.FAILED ||
                stage == LaunchStage.CANCELLED

        fun snapshot(): LaunchSessionInfo = LaunchSessionInfo(
            sessionId = id,
            packageName = packageName,
            userId = userId,
            stage = stage,
            startedAt = startedAt,
            slot = slot,
            pid = pid,
            processName = processName,
            message = message
        )
    }

    private val lock = Any()
    private val sessions = LinkedHashMap<Int, Session>()
    private var nextId = 1

    /**
     * Reserves a session, or returns the live session for the same app.
     *
     * A session in a terminal state (RUNNING/FAILED/CANCELLED) is not reused: launching a
     * running app again should bring it forward, which the host decides, not this registry.
     */
    fun reserve(packageName: String, userId: Int, token: String): Session = synchronized(lock) {
        sessions.values
            .firstOrNull { it.packageName == packageName && it.userId == userId && !it.isTerminal }
            ?.let { return it }
        val session = Session(nextId++, packageName, userId, token, clock())
        sessions[session.id] = session
        session
    }

    fun find(sessionId: Int): Session? = synchronized(lock) { sessions[sessionId] }

    fun findForPackage(packageName: String, userId: Int): Session? = synchronized(lock) {
        sessions.values.firstOrNull { it.packageName == packageName && it.userId == userId }
    }

    fun all(): List<LaunchSessionInfo> = synchronized(lock) {
        sessions.values.map { it.snapshot() }
    }

    fun updateStage(sessionId: Int, stage: LaunchStage, message: String = ""): LaunchSessionInfo? =
        synchronized(lock) {
            val session = sessions[sessionId] ?: return null
            session.stage = stage
            session.message = message
            session.updatedAt = clock()
            if (stage == LaunchStage.FAILED || stage == LaunchStage.CANCELLED) {
                session.pid = 0
                session.processName = ""
            }
            session.snapshot()
        }

    fun attachProcess(sessionId: Int, slot: Int, pid: Int, processName: String): Boolean =
        synchronized(lock) {
            val session = sessions[sessionId] ?: return false
            session.slot = slot
            session.pid = pid
            session.processName = processName
            session.updatedAt = clock()
            true
        }

    fun remove(sessionId: Int): LaunchSessionInfo? = synchronized(lock) {
        sessions.remove(sessionId)?.snapshot()
    }

    /**
     * Returns the sessions that have been in a non-terminal stage for longer than [timeoutMs].
     * The engine fails those and releases their slots so a stuck guest cannot leak a process.
     */
    fun stale(timeoutMs: Long): List<LaunchSessionInfo> = synchronized(lock) {
        val now = clock()
        sessions.values
            .filter { !it.isTerminal && now - it.updatedAt > timeoutMs }
            .map { it.snapshot() }
    }

    /** Drops terminal sessions older than [retentionMs] so the list does not grow forever. */
    fun pruneTerminal(retentionMs: Long): List<Int> = synchronized(lock) {
        val now = clock()
        val expired = sessions.values
            .filter { it.isTerminal && now - it.updatedAt > retentionMs }
            .map { it.id }
        expired.forEach { sessions.remove(it) }
        expired
    }

    fun clear(): List<LaunchSessionInfo> = synchronized(lock) {
        val snapshot = sessions.values.map { it.snapshot() }
        sessions.clear()
        snapshot
    }
}
