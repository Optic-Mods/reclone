package io.reclone.engine.compat

import android.app.PendingIntent
import io.reclone.engine.api.Capability

/**
 * Strategy for version-dependent behaviour. A future Android release can be
 * supported by supplying a new policy without touching the engine facade.
 */
interface CompatPolicy {
    fun notificationChannelRequired(): Boolean
    fun scopedStorageRequired(): Boolean
    fun foregroundServiceTypeRequired(): Boolean
    fun attributionSourceAvailable(): Boolean

    /** Returns flags safe for the current platform. */
    fun pendingIntentFlags(baseFlags: Int): Int

    fun describe(): List<Capability>
}

class DefaultCompatPolicy : CompatPolicy {
    override fun notificationChannelRequired(): Boolean =
        AndroidCompat.notificationChannelsRequired()

    override fun scopedStorageRequired(): Boolean = AndroidCompat.scopedStorageRequired()

    override fun foregroundServiceTypeRequired(): Boolean =
        AndroidCompat.foregroundServiceTypesAvailable()

    override fun attributionSourceAvailable(): Boolean =
        AndroidCompat.attributionSourceAvailable()

    override fun pendingIntentFlags(baseFlags: Int): Int =
        if (AndroidCompat.pendingIntentMutabilityRequired()) {
            baseFlags or PendingIntent.FLAG_IMMUTABLE
        } else {
            baseFlags
        }

    override fun describe(): List<Capability> = AndroidCompat.capabilities()
}
