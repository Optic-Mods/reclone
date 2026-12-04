package io.reclone.engine.process

import android.content.Context
import android.content.Intent
import io.reclone.engine.ipc.EngineBinderRegistry
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestObserver
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.runtime.GuestProcessService
import io.reclone.engine.runtime.GuestProcessSlot0
import io.reclone.engine.runtime.GuestProcessSlot1
import io.reclone.engine.runtime.GuestProcessSlot2
import io.reclone.engine.runtime.GuestProcessSlot3
import java.util.UUID

/**
 * Starts real OS processes from the manifest-declared guest service pool and
 * tracks their lifecycle through the host Binder registry.
 *
 * A guest attaches back with its real pid and process name; slots are released
 * when its binder dies or when the host requests a stop.
 */
class BinderProcessAllocator(
    private val context: Context,
    private val transport: EngineTransport
) : ProcessAllocator {

    private val lock = Any()
    private val slots = LinkedHashMap<String, ProcessSlot>()

    /** Binder death must release the allocator slot, not just the registry entry. */
    private val detachObserver = object : GuestObserver {
        override fun onGuestAttached(info: GuestProcessInfo) = Unit

        override fun onGuestDetached(slotId: Int) {
            synchronized(lock) { slots.remove("slot-$slotId") }
        }
    }

    init {
        transport.addObserver(detachObserver)
    }

    override fun allocate(packageName: String, userId: Int): ProcessSlot? {
        // Never hand the same :guestN service to two live slots.
        val index = synchronized(lock) {
            val used = slots.values.mapNotNull {
                it.processName.removePrefix(":guest").toIntOrNull()
            }.toSet()
            (0 until GUEST_SERVICES.size).firstOrNull { it !in used }
        } ?: return null

        val token = UUID.randomUUID().toString()
        val numericSlot = EngineBinderRegistry.allocateSlot(token)
        val slot = ProcessSlot(
            id = "slot-$numericSlot",
            packageName = packageName,
            userId = userId,
            token = token,
            processName = ":guest$index"
        )
        if (!startGuest(slot, index)) {
            EngineBinderRegistry.unregister(numericSlot)
            return null
        }
        synchronized(lock) { slots[slot.id] = slot }
        return slot
    }

    override fun release(slotId: String): Boolean {
        val slot = synchronized(lock) { slots.remove(slotId) } ?: return false
        val numericSlot = slot.id.removePrefix("slot-").toIntOrNull() ?: return false
        try {
            transport.guestForSlot(numericSlot)?.stop()
        } catch (error: Throwable) {
            // Guest may already be gone; unregistering below is still required.
        }
        transport.unregisterGuest(numericSlot)
        val index = slot.processName.removePrefix(":guest").toIntOrNull() ?: 0
        val service = GUEST_SERVICES.getOrNull(index) ?: return true
        context.stopService(Intent(context, service))
        return true
    }

    override fun allocated(): List<ProcessSlot> = synchronized(lock) {
        slots.values.toList()
    }

    private fun startGuest(slot: ProcessSlot, index: Int): Boolean {
        val service = GUEST_SERVICES.getOrNull(index) ?: return false
        val intent = Intent(context, service).apply {
            putExtra(GuestProcessService.EXTRA_SLOT_ID, slot.id.removePrefix("slot-").toInt())
            putExtra(GuestProcessService.EXTRA_PACKAGE_NAME, slot.packageName)
            putExtra(GuestProcessService.EXTRA_USER_ID, slot.userId)
            putExtra(GuestProcessService.EXTRA_TOKEN, slot.token)
            putExtra(GuestProcessService.EXTRA_PROCESS_NAME, slot.processName)
        }
        return try {
            context.startService(intent) != null
        } catch (error: Throwable) {
            false
        }
    }

    private companion object {
        val GUEST_SERVICES = arrayOf(
            GuestProcessSlot0::class.java,
            GuestProcessSlot1::class.java,
            GuestProcessSlot2::class.java,
            GuestProcessSlot3::class.java
        )
    }
}
