package io.reclone.engine.process

import java.util.UUID

/** A reserved execution slot. A real engine maps it to an OS process. */
data class ProcessSlot(
    val id: String,
    val packageName: String,
    val userId: Int,
    val token: String,
    val processName: String = ""
)

/** Boundary between the engine facade and the process model. */
interface ProcessAllocator {
    fun allocate(packageName: String, userId: Int): ProcessSlot?
    fun release(slotId: String): Boolean
    fun allocated(): List<ProcessSlot>
}

/** Testable fallback: reserves in-memory slots without starting processes. */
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
