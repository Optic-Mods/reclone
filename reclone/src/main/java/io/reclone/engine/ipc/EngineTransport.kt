package io.reclone.engine.ipc

/** Observes guest attach/detach without exposing Binder types to the engine facade. */
interface GuestObserver {
    fun onGuestAttached(info: GuestProcessInfo)
    fun onGuestDetached(slotId: Int)
}

/** Local abstraction over the host Binder service. */
interface EngineTransport {
    val available: Boolean

    fun start(): Boolean
    fun stop()

    fun registerGuest(
        info: GuestProcessInfo,
        guest: IGuestProcess,
        callback: IGuestCallback
    ): Int

    fun unregisterGuest(slotId: Int)
    fun registeredGuests(): List<GuestProcessInfo>
    fun guestForSlot(slotId: Int): IGuestProcess?
    fun addObserver(observer: GuestObserver)
    fun removeObserver(observer: GuestObserver)
}
