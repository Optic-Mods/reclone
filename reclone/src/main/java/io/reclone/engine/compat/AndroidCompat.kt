package io.reclone.engine.compat

import android.os.Build
import io.reclone.engine.api.Capability

/**
 * Single place for API-level knowledge. Engine code should call these helpers
 * instead of comparing Build.VERSION.SDK_INT inline.
 */
object AndroidCompat {
    val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    fun isAtLeast(apiLevel: Int): Boolean = Build.VERSION.SDK_INT >= apiLevel

    /** Notification channels became mandatory on O (API 26). */
    fun notificationChannelsRequired(): Boolean = isAtLeast(26)

    /** Scoped storage changed external-storage access on Q (API 29). */
    fun scopedStorageRequired(): Boolean = isAtLeast(29)

    /** Foreground service types were introduced on Q (API 29). */
    fun foregroundServiceTypesAvailable(): Boolean = isAtLeast(29)

    /** AttributionSource APIs are absent before S (API 31); guard every hook against null. */
    fun attributionSourceAvailable(): Boolean = isAtLeast(31)

    /** Android 12 requires mutability flags on every PendingIntent. */
    fun pendingIntentMutabilityRequired(): Boolean = isAtLeast(31)

    fun capabilities(): List<Capability> = listOf(
        Capability(
            "Notification channels",
            notificationChannelsRequired(),
            "Required from API 26; engine services must create a channel before starting."
        ),
        Capability(
            "Scoped storage",
            scopedStorageRequired(),
            "API 29+ uses scoped storage; virtual file paths must be redirected."
        ),
        Capability(
            "Foreground service types",
            foregroundServiceTypesAvailable(),
            "API 29+ requires an explicit foreground service type."
        ),
        Capability(
            "AttributionSource hooks",
            attributionSourceAvailable(),
            "API 31+ only; skip these hooks on older releases."
        ),
        Capability(
            "PendingIntent mutability",
            pendingIntentMutabilityRequired(),
            "API 31+ requires FLAG_IMMUTABLE or FLAG_MUTABLE."
        )
    )
}
