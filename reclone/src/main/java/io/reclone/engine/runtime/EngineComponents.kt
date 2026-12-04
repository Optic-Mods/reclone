package io.reclone.engine.runtime

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.IBinder
import android.util.Log
import io.reclone.engine.ipc.EngineBinderRegistry
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.ipc.IVirtualEngineService
import io.reclone.engine.ipc.PermissionRequest

/** Host-side Binder facade. Non-exported: only ReClone's own processes can bind. */
class VirtualEngineService : Service() {
    private val binder: IBinder = EngineServiceBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        private val sharedBinder = EngineServiceBinder()

        /** Synchronous access for the host process; guests use onBind() over Binder. */
        fun localBinder(): IVirtualEngineService.Stub = sharedBinder
    }
}

/**
 * Binder surface of the host registry.
 *
 * Every method is defensive: a guest that dies mid-call must not take the host process down,
 * so calls are wrapped and failures are logged rather than propagated across Binder.
 */
private class EngineServiceBinder : IVirtualEngineService.Stub() {
    override fun registerGuest(
        info: GuestProcessInfo?,
        guest: IGuestProcess?,
        callback: IGuestCallback?
    ): Int {
        if (info == null || guest == null) return -1
        return EngineBinderRegistry.register(info, guest, callback)
    }

    override fun unregisterGuest(slotId: Int) = EngineBinderRegistry.unregister(slotId)

    override fun registeredGuests(): List<GuestProcessInfo> = EngineBinderRegistry.guests()

    override fun guestForSlot(slotId: Int): IGuestProcess? = EngineBinderRegistry.guestFor(slotId)

    override fun reportLaunchResult(sessionId: Int, success: Boolean, message: String?) {
        val launches = EngineHostBridge.launches ?: return
        runCatching { launches.onLaunchResult(sessionId, success, message.orEmpty()) }
            .onFailure { Log.w(TAG, "reportLaunchResult failed", it) }
    }

    override fun requestGuestPermission(request: PermissionRequest?): Boolean {
        if (request == null) return false
        val bridge = EngineHostBridge.permissions ?: return false
        return runCatching { bridge.onGuestPermissionRequest(request) }
            .onFailure { Log.w(TAG, "requestGuestPermission failed", it) }
            .getOrDefault(false)
    }

    override fun deliverPermissionResult(
        sessionId: Int,
        requestId: Int,
        permissions: Array<out String>?,
        grantResults: IntArray?
    ) {
        val guest = EngineHostBridge.guestForSession?.invoke(sessionId) ?: return
        runCatching {
            guest.onPermissionResult(
                sessionId,
                requestId,
                permissions ?: emptyArray(),
                grantResults ?: IntArray(0)
            )
        }.onFailure { Log.w(TAG, "deliverPermissionResult failed", it) }
    }

    override fun cancelSession(sessionId: Int) {
        val guest = EngineHostBridge.guestForSession?.invoke(sessionId) ?: return
        runCatching { guest.onSessionCancelled(sessionId, "Cancelled by host") }
            .onFailure { Log.w(TAG, "cancelSession failed", it) }
    }

    private companion object {
        const val TAG = "ReCloneEngineBinder"
    }
}

/**
 * Engine-internal data sharing point for the host process. Guest components have their own
 * generated providers (see :virtual-components); this one exposes the engine's app list to
 * engine-owned UI in secondary host processes.
 */
class VirtualEngineProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String? = null
}
