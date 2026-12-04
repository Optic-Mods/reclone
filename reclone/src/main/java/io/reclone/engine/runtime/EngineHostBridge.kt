package io.reclone.engine.runtime

import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.launch.LaunchCoordinator

/**
 * Host-process services the engine installs and the engine UI reads.
 *
 * [ReCloneEngine] populates this once during initialisation; [io.reclone.engine.ui.LaunchActivity]
 * and [io.reclone.engine.ui.PermissionActivity] read it instead of holding the engine itself. That
 * keeps those activities free of engine internals and makes them usable from a cold process (the
 * platform can recreate an activity without re-running engine initialisation).
 */
object EngineHostBridge {

    /** Launch orchestration: session reservation and guest process allocation. */
    @Volatile
    var launches: LaunchCoordinator? = null

    /** Permission coordination: forwards guest requests to the host permission UI. */
    @Volatile
    var permissions: GuestPermissionCoordinator? = null

    /** Resolves the guest binder of a session, or null when the session is not running. */
    @Volatile
    var guestForSession: ((Int) -> IGuestProcess?)? = null
}
