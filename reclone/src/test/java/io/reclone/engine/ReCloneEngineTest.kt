package io.reclone.engine

import io.reclone.engine.api.EngineState
import io.reclone.engine.ipc.EngineTransport
import io.reclone.engine.ipc.GuestObserver
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.process.InMemoryProcessAllocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReCloneEngineTest {

    private class NoopTransport : EngineTransport {
        override val available: Boolean = true
        override fun start(): Boolean = true
        override fun stop() = Unit
        override fun registerGuest(
            info: GuestProcessInfo,
            guest: IGuestProcess,
            callback: IGuestCallback
        ): Int = info.slotId
        override fun unregisterGuest(slotId: Int) = Unit
        override fun registeredGuests(): List<GuestProcessInfo> = emptyList()
        override fun guestForSlot(slotId: Int): IGuestProcess? = null
        override fun addObserver(observer: GuestObserver) = Unit
        override fun removeObserver(observer: GuestObserver) = Unit
    }

    @Test
    fun launchRejectsUnknownPackageWithoutStartingProcess() {
        val allocator = InMemoryProcessAllocator()
        val engine = ReCloneEngine(
            processAllocator = allocator,
            transport = NoopTransport()
        )

        val result = engine.launch("com.not.added")

        assertFalse(result.success)
        assertTrue(result.message.contains("not added"))
        assertTrue(allocator.allocated().isEmpty())
    }

    @Test
    fun freshEngineReportsUninitializedStateAndNoProcesses() {
        val engine = ReCloneEngine(
            processAllocator = InMemoryProcessAllocator(),
            transport = NoopTransport()
        )

        assertEquals(EngineState.UNINITIALIZED, engine.state)
        assertTrue(engine.runningProcesses().isEmpty())
        assertFalse(engine.stop("com.not.added"))
    }
}
