package io.reclone.engine.process

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import io.reclone.engine.ipc.EngineBinderRegistry
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestObserver
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.launch.LaunchSpec
import io.reclone.engine.runtime.GuestProcessContract
import io.reclone.engine.virtual.VirtualComponentCatalog
import java.util.UUID

/**
 * Starts real OS processes from the generated `:guestN` pool and tracks their lifecycle
 * through the host Binder registry.
 *
 * Each slot is a distinct generated service declared with `android:process=":guestN"`, so the
 * platform forks a separate process (with its own ClassLoader, static state and crash domain)
 * and the guest attaches back with its real pid. Slots are released when the guest binder dies,
 * when the host stops it, or when startup fails — a failed start never keeps the index.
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

    override fun allocate(packageName: String, userId: Int, launch: LaunchSpec?): ProcessSlot? {
        val index = synchronized(lock) {
            val used = slots.values.map { it.index }.toSet()
            (0 until VirtualComponentCatalog.slotCount).firstOrNull { it !in used }
        } ?: run {
            Log.w(TAG, "no free guest slot for $packageName (pool size ${VirtualComponentCatalog.slotCount})")
            return null
        }

        val token = launch?.token ?: UUID.randomUUID().toString()
        // The pool index is the registration id too: the guest reads it from its own service
        // intent, so the token and the id can never disagree.
        EngineBinderRegistry.expectGuest(index, token)
        val processName = VirtualComponentCatalog.processName(index)
        val slot = ProcessSlot(
            id = "slot-$index",
            packageName = packageName,
            userId = userId,
            token = token,
            processName = processName,
            index = index
        )

        val spec = launch?.copy(slot = index, processName = processName, token = token)
        if (!startGuest(slot, spec)) {
            EngineBinderRegistry.unregister(index)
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
        stopService(slot.index)
        return true
    }

    override fun allocated(): List<ProcessSlot> = synchronized(lock) {
        slots.values.toList()
    }

    private fun startGuest(slot: ProcessSlot, spec: LaunchSpec?): Boolean {
        if (slot.index < 0 || !VirtualComponentCatalog.isValidSlot(slot.index)) return false
        val intent = if (spec != null) {
            GuestProcessContract.intentFor(context, spec)
        } else {
            // Slot-only start (diagnostics): the service still reports its process identity.
            Intent().setComponent(
                ComponentName(
                    context.packageName,
                    VirtualComponentCatalog.serviceClassName(slot.index)
                )
            ).apply {
                putExtra(GuestProcessContract.EXTRA_SLOT_INDEX, slot.index)
                putExtra(GuestProcessContract.EXTRA_PACKAGE_NAME, slot.packageName)
                putExtra(GuestProcessContract.EXTRA_USER_ID, slot.userId)
                putExtra(GuestProcessContract.EXTRA_TOKEN, slot.token)
                putExtra(GuestProcessContract.EXTRA_PROCESS_NAME, slot.processName)
            }
        }
        return try {
            context.startService(intent) != null
        } catch (error: Throwable) {
            Log.w(TAG, "could not start ${slot.processName}", error)
            false
        }
    }

    private fun stopService(index: Int) {
        if (!VirtualComponentCatalog.isValidSlot(index)) return
        val component = ComponentName(
            context.packageName,
            VirtualComponentCatalog.serviceClassName(index)
        )
        runCatching { context.stopService(Intent().setComponent(component)) }
    }

    private companion object {
        const val TAG = "ReCloneSlots"
    }
}
