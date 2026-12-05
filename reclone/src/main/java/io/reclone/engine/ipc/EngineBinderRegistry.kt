package io.reclone.engine.ipc

import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.CopyOnWriteArrayList

/** Host-side registry of attached guest processes, shared by all ReClone processes. */
object EngineBinderRegistry {
    private class Registration(
        val info: GuestProcessInfo,
        val guest: IGuestProcess,
        val callback: IGuestCallback?,
        val death: IBinder.DeathRecipient
    )

    private val lock = Any()
    private val registrations = LinkedHashMap<Int, Registration>()
    private val expectedTokens = HashMap<Int, String>()
    private val observers = CopyOnWriteArrayList<GuestObserver>()
    /**
     * Declares the token the guest of [slotId] must present when it attaches.
     *
     * [slotId] is the component-pool index (`:guestN`), which is the one identifier the host and
     * the guest both already know: the guest derives it from its own service intent, so no
     * host-allocated counter is involved. The host used to mint a separate 1-based id here while
     * the guest reported the 0-based index, which made every single registration fail — slot 0 was
     * refused outright and every later slot presented a token registered under the next id.
     */
    fun expectGuest(slotId: Int, token: String) = synchronized(lock) {
        expectedTokens[slotId] = token
    }

    fun register(info: GuestProcessInfo, guest: IGuestProcess, callback: IGuestCallback?): Int {
        val expected = synchronized(lock) { expectedTokens[info.slotId] }
        if (info.slotId < 0 || expected == null || expected != info.token) return -1

        val death = IBinder.DeathRecipient { unregister(info.slotId) }
        val registration = Registration(info, guest, callback, death)
        val previous = synchronized(lock) { registrations.put(info.slotId, registration) }
        if (previous != null) {
            try {
                previous.guest.asBinder().unlinkToDeath(previous.death, 0)
            } catch (error: RemoteException) {
                // Old guest is already gone.
            }
        }
        try {
            guest.asBinder().linkToDeath(death, 0)
        } catch (error: RemoteException) {
            synchronized(lock) {
                if (registrations[info.slotId] === registration) registrations.remove(info.slotId)
            }
            return -1
        }
        if (!guest.asBinder().isBinderAlive) {
            unregister(info.slotId)
            return -1
        }
        observers.forEach { it.onGuestAttached(info) }
        try {
            callback?.onAttached(info)
        } catch (error: RemoteException) {
            // Guest died during the callback; its death recipient cleans up.
        }
        return info.slotId
    }

    fun unregister(slotId: Int) {
        val removed = synchronized(lock) {
            expectedTokens.remove(slotId)
            registrations.remove(slotId)
        }
        if (removed != null) {
            try {
                removed.guest.asBinder().unlinkToDeath(removed.death, 0)
            } catch (error: RemoteException) {
                // Already dead.
            }
            observers.forEach { it.onGuestDetached(slotId) }
        }
    }

    fun guests(): List<GuestProcessInfo> = synchronized(lock) {
        registrations.values.map { it.info }
    }

    fun guestFor(slotId: Int): IGuestProcess? = synchronized(lock) {
        registrations[slotId]?.guest
    }

    fun requestStop(slotId: Int): Boolean {
        val registration = synchronized(lock) { registrations[slotId] } ?: return false
        try {
            registration.guest.stop()
            registration.callback?.onStopRequested()
        } catch (error: RemoteException) {
            return false
        }
        return true
    }

    fun addObserver(observer: GuestObserver) {
        observers.addIfAbsent(observer)
    }

    fun removeObserver(observer: GuestObserver) {
        observers.remove(observer)
    }
}
