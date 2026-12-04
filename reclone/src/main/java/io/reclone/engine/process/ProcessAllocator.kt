package io.reclone.engine.process

import java.util.UUID

/** A reserved execution slot. Today this is metadata only; a future engine maps it to a real process. */
data class ProcessSlot(
    val id: String,
    val packageName: String,
    val userId: Int,
    val token: String
)

/**
 * Boundary between the engine facade and the process model.
 *
 * A real implementation can back this with a daemon service and per-app
 * processes without changing the public [io.reclone.engine.api.VirtualEngine] API.
 */
interface ProcessAllocator {
    fun allocate(packageName: String, userId: Int): ProcessSlot?
    fun release(slotId: String): Boolean
    fun allocated(): List<ProcessSlot>
}

/** Foundation allocator: reserves in-memory slots but does not start processes. */
class InMemoryProcessAllocator : ProcessAllocator {
    private val lock = Any()
    private val slots = LinkedHashMap<String, ProcessSlot>()
    private var nextId = 1

    override fun allocate(packageName: String, userId: Int): ProcessSlot = synchronized(lock) {
        val slot = ProcessSlot(
            id = "slot-${nextId++}",
            packageName = packageName,
            userId = userId,
            token = UUID.randomUUID().toString()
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
