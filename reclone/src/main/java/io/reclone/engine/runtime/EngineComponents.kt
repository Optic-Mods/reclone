package io.reclone.engine.runtime

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.IBinder
import io.reclone.engine.ipc.EngineBinderRegistry
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.ipc.IVirtualEngineService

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
}

/**
 * Engine-internal data sharing point. Storage redirection is not implemented yet;
 * keeping the provider here gives future guest components a stable authority.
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
