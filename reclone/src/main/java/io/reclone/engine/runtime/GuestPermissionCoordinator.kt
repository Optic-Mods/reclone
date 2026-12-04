package io.reclone.engine.runtime

import android.content.Context
import android.content.Intent
import android.util.Log
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.PermissionRequest
import io.reclone.engine.launch.LaunchSessionRegistry
import io.reclone.engine.permission.PermissionManager
import io.reclone.engine.ui.PermissionActivity

/**
 * Host side of virtualized permission handling.
 *
 * A guest process never talks to the platform's permission APIs directly: its hooks forward
 * every request here, where the engine maps it to the session's real package, refuses anything
 * the host has not declared, and shows the platform dialog through [PermissionActivity]. The
 * answer is then delivered back to the waiting guest, which applies it as a normal
 * `onRequestPermissionsResult`.
 */
class GuestPermissionCoordinator(
    private val context: Context,
    private val manager: PermissionManager,
    private val transport: EngineTransport,
    private val sessions: LaunchSessionRegistry
) : GuestPermissionBridge {

    override fun onGuestPermissionRequest(request: PermissionRequest): Boolean {
        val session = sessions.find(request.sessionId) ?: run {
            Log.w(TAG, "permission request for unknown session ${request.sessionId}")
            return false
        }
        // The guest's claim about its own package is never trusted; the session decides.
        if (session.packageName != request.packageName) {
            Log.w(TAG, "permission request package mismatch for session ${request.sessionId}")
            return false
        }
        val declared = manager.declaredByHost(request.permissions)
        if (declared.isEmpty()) {
            // Nothing the host can delegate: answer immediately with denials so the guest does
            // not hang waiting for a dialog that will never be shown.
            deliver(
                session.id,
                request.requestId,
                request.permissions,
                IntArray(request.permissions.size) { android.content.pm.PackageManager.PERMISSION_DENIED }
            )
            return true
        }
        val pending = manager.markPending(session.packageName, session.userId, declared.toTypedArray())
        if (pending.isEmpty()) {
            deliver(
                session.id,
                request.requestId,
                declared.toTypedArray(),
                IntArray(declared.size) { android.content.pm.PackageManager.PERMISSION_DENIED }
            )
            return true
        }
        return try {
            context.startActivity(
                Intent(context, PermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(PermissionActivity.EXTRA_SESSION_ID, session.id)
                    putExtra(PermissionActivity.EXTRA_REQUEST_ID, request.requestId)
                    putExtra(PermissionActivity.EXTRA_PACKAGE_NAME, session.packageName)
                    putExtra(PermissionActivity.EXTRA_USER_ID, session.userId)
                    putExtra(PermissionActivity.EXTRA_PERMISSIONS, pending.toTypedArray())
                }
            )
            true
        } catch (error: Throwable) {
            Log.e(TAG, "could not show the permission screen", error)
            deliver(
                session.id,
                request.requestId,
                pending.toTypedArray(),
                IntArray(pending.size) { android.content.pm.PackageManager.PERMISSION_DENIED }
            )
            true
        }
    }

    /**
     * Sends the platform outcome back to the guest process that asked.
     *
     * Also persists the decision, so a later `checkSelfPermission` inside the guest returns the
     * same answer without another round-trip.
     */
    override fun deliver(
        sessionId: Int,
        requestId: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ): Boolean {
        val session = sessions.find(sessionId) ?: return false
        manager.recordResult(session.packageName, session.userId, permissions, grantResults)
        val guest = if (session.slot < 0) null else transport.guestForSlot(session.slot)
        if (guest == null) {
            Log.w(TAG, "guest of session $sessionId is gone; decision stored only")
            return false
        }
        return runCatching {
            guest.onPermissionResult(sessionId, requestId, permissions, grantResults)
            true
        }.getOrElse {
            Log.w(TAG, "could not deliver permission result", it)
            false
        }
    }

    private companion object {
        const val TAG = "ReClonePermissions"
    }
}
