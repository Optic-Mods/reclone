package io.reclone.engine.process

import io.reclone.engine.launch.LaunchSpec
import java.util.UUID

/** A reserved execution slot. A real engine maps it to an OS process. */
data class ProcessSlot(
    val id: String,
    val packageName: String,
    val userId: Int,
    val token: String,
    val processName: String = "",
    /** Index of the `:guestN` pool entry backing this slot, or -1 for in-memory slots. */
    val index: Int = -1
)

/** Boundary between the engine facade and the process model. */
interface ProcessAllocator {
    /**
     * Reserves a slot and starts its OS process.
     *
     * [launch] is the payload the process needs to boot its runtime; allocators that do not
     * start real processes ignore it.
     */
    fun allocate(packageName: String, userId: Int, launch: LaunchSpec? = null): ProcessSlot?
    fun release(slotId: String): Boolean
    fun allocated(): List<ProcessSlot>

    /** Stops every slot of one app. Returns the number of slots released. */
    fun releaseAll(packageName: String, userId: Int): Int {
        val matching = allocated().filter {
            it.packageName == packageName && it.userId == userId
        }
        return matching.count { release(it.id) }
    }
}

/** Testable fallback: reserves in-memory slots without starting processes. */
class InMemoryProcessAllocator : ProcessAllocator {
    private val lock = Any()
    private val slots = LinkedHashMap<String, ProcessSlot>()
    private var nextId = 1

    override fun allocate(packageName: String, userId: Int, launch: LaunchSpec?): ProcessSlot =
        synchronized(lock) {
            val slot = ProcessSlot(
                id = "slot-${nextId++}",
                packageName = packageName,
                userId = userId,
                token = launch?.token ?: UUID.randomUUID().toString()
            )
            slots[slot.id] = slot
            slot
        }

    override fun release(slotId: String): Boolean = synchronized(lock) {
        slots.remove(slotId) != null
    }

    override fun allocated(): List<ProcessSlot> = synchronized(lock) {
        slots.values.toList()
    }
}
