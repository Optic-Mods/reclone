package io.reclone.engine.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCompatTest {

    @Test
    fun capabilityCatalogueCoversEveryCompatibilityBoundary() {
        val names = AndroidCompat.capabilities().map { it.name }

        assertEquals(5, names.size)
        assertTrue(names.contains("Notification channels"))
        assertTrue(names.contains("Scoped storage"))
        assertTrue(names.contains("Foreground service types"))
        assertTrue(names.contains("AttributionSource hooks"))
        assertTrue(names.contains("PendingIntent mutability"))
    }

    @Test
    fun defaultPolicyDelegatesToCompatHelpers() {
        val policy = DefaultCompatPolicy()

        assertEquals(AndroidCompat.notificationChannelsRequired(), policy.notificationChannelRequired())
        assertEquals(AndroidCompat.scopedStorageRequired(), policy.scopedStorageRequired())
        assertEquals(AndroidCompat.foregroundServiceTypesAvailable(), policy.foregroundServiceTypeRequired())
        assertEquals(AndroidCompat.attributionSourceAvailable(), policy.attributionSourceAvailable())
        assertEquals(AndroidCompat.capabilities(), policy.describe())
    }
}
