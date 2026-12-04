package io.reclone.engine.runtime

import io.reclone.engine.ipc.PermissionRequest

/**
 * Host-side sink for permission requests that originate in a guest process.
 *
 * Implemented by the permission layer; kept as an interface so the runtime does not depend on
 * the UI that collects the answer.
 */
interface GuestPermissionBridge {

    /** @return false when the request cannot be handled (unknown session, no UI available). */
    fun onGuestPermissionRequest(request: PermissionRequest): Boolean

    /** Delivers a platform decision back to the guest that asked for it. */
    fun deliver(
        sessionId: Int,
        requestId: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ): Boolean
}
