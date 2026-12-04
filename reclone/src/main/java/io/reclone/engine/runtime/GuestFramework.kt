package io.reclone.engine.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.ipc.IVirtualEngineService
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Guest-side bootstrap. Runs inside a :guestN process and attaches the process
 * back to the host registry through the AIDL service.
 */
object GuestFramework {
    @Volatile
    var host: IVirtualEngineService? = null
        private set

    @Volatile
    var info: GuestProcessInfo? = null
        private set

    private val attachedListeners = CopyOnWriteArrayList<(GuestProcessInfo) -> Unit>()
    private var connection: ServiceConnection? = null

    fun attach(
        context: Context,
        processInfo: GuestProcessInfo,
        guest: IGuestProcess,
        callback: IGuestCallback
    ): Boolean {
        info = processInfo
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    cleanup(context)
                    return
                }
                val service = IVirtualEngineService.Stub.asInterface(binder)
                val slot = service.registerGuest(processInfo, guest, callback)
                if (slot > 0) {
                    host = service
                    attachedListeners.forEach { it(processInfo) }
                } else {
                    cleanup(context)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                host = null
            }
        }
        connection = serviceConnection
        val bound = context.bindService(
            Intent(context, VirtualEngineService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
        if (!bound) cleanup(context)
        return bound
    }

    private fun cleanup(context: Context) {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        host = null
        info = null
    }

    fun onAttached(listener: (GuestProcessInfo) -> Unit) {
        attachedListeners.addIfAbsent(listener)
    }

    fun detach(context: Context) {
        val current = connection ?: return
        connection = null
        info?.let { runCatching { host?.unregisterGuest(it.slotId) } }
        host = null
        runCatching { context.unbindService(current) }
    }
}
