package io.reclone.engine.ipc

import io.reclone.engine.runtime.VirtualEngineService

/**
 * Host-side Binder client. The host service runs in the main process, so its Stub
 * is obtained synchronously while guest processes reach the same service through
 * real Binder transactions (see GuestFramework).
 */
class BinderEngineTransport : EngineTransport {
    private val service: IVirtualEngineService by lazy { VirtualEngineService.localBinder() }

    override val available: Boolean get() = true

    override fun start(): Boolean {
        service // Initialize the registry before any guest process is started.
        return true
    }

    override fun stop() = Unit

    override fun registerGuest(
        info: GuestProcessInfo,
        guest: IGuestProcess,
        callback: IGuestCallback
    ): Int = service.registerGuest(info, guest, callback)

    override fun unregisterGuest(slotId: Int) = service.unregisterGuest(slotId)

    override fun registeredGuests(): List<GuestProcessInfo> = service.registeredGuests()

    override fun guestForSlot(slotId: Int): IGuestProcess? = service.guestForSlot(slotId)

    override fun addObserver(observer: GuestObserver) = EngineBinderRegistry.addObserver(observer)

    override fun removeObserver(observer: GuestObserver) = EngineBinderRegistry.removeObserver(observer)
}
