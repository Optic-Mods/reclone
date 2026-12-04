package io.reclone.engine.ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestProcessInfoTest {

    @Test
    fun parcelableCarriesIdentityAcrossItsFields() {
        // Java parcelable: positional args, named ones do not compile.
        val info = GuestProcessInfo(
            7,
            "com.example.app",
            2,
            1234,
            ":guest3",
            "token-7"
        )

        assertEquals(7, info.slotId)
        assertEquals("com.example.app", info.packageName)
        assertEquals(2, info.userId)
        assertEquals(1234, info.pid)
        assertEquals(":guest3", info.processName)
        assertEquals("token-7", info.token)
        assertEquals(0, info.describeContents())
        assertTrue(info.toString().contains("com.example.app"))
    }
}
