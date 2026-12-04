package io.reclone.engine.process

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InMemoryProcessAllocatorTest {

    @Test
    fun allocateReservesUniqueSlotWithToken() {
        val allocator = InMemoryProcessAllocator()

        val first = allocator.allocate("com.example.one", 0)
        val second = allocator.allocate("com.example.two", 1)

        assertNotEquals(first.id, second.id)
        assertNotEquals(first.token, second.token)
        assertEquals("com.example.one", first.packageName)
        assertEquals(1, second.userId)
        assertEquals(2, allocator.allocated().size)
    }

    @Test
    fun releaseRemovesOnlyRequestedSlot() {
        val allocator = InMemoryProcessAllocator()
        val first = allocator.allocate("com.example.one", 0)
        val second = allocator.allocate("com.example.two", 0)

        assertTrue(allocator.release(first.id))
        assertFalse(allocator.release(first.id))
        assertEquals(listOf(second), allocator.allocated())
    }
}
