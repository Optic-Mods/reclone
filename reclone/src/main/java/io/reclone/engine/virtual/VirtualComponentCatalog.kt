package io.reclone.engine.virtual

import io.reclone.engine.BuildConfig

/**
 * Names of the generated virtual components, addressed by string only.
 *
 * `:reclone` deliberately does not depend on `:virtual-components` (that module depends on
 * this one for the base classes), so the engine never hard-links a generated type. The slot
 * count comes from the same Gradle property that generates the components, which is what
 * keeps the manifest, the generated classes and the engine in agreement.
 *
 * A guest process is identified by its slot index: slot N runs in `:guestN` and uses
 * `GuestProxyActivityN` / `GuestProxyServiceN` / `GuestProxyProviderN`.
 */
object VirtualComponentCatalog {

    const val COMPONENT_PACKAGE = "io.reclone.virtual.components"

    /** Number of guest slots compiled into the app. */
    val slotCount: Int get() = BuildConfig.VIRTUAL_SLOT_COUNT

    /**
     * Spare proxy activities per slot, used to host activity starts that happen *inside* a guest.
     *
     * An app that opens its own second screen (an ad's fullscreen view, a settings page) calls
     * `startActivity` with its own component name. Left alone, that intent reaches the real
     * `ActivityTaskManager`, which resolves it against the *installed* package and rejects it with
     * "not exported from uid ..." (or, worse, opens the real app). The start is redirected onto one
     * of these spares instead, so the screen appears inside the guest process.
     *
     * They are separate classes per slot rather than one reused class because the engine has to
     * know which redirect each running activity corresponds to; a distinct component name is that
     * identity.
     */
    val pendingActivityCount: Int get() = BuildConfig.VIRTUAL_PENDING_ACTIVITY_COUNT

    fun isValidSlot(slot: Int): Boolean = slot in 0 until slotCount

    fun isValidPendingIndex(index: Int): Boolean = index in 0 until pendingActivityCount

    /**
     * Nth spare proxy activity of a slot, e.g. `GuestProxyActivity0_2`.
     *
     * @param index within `0 until pendingActivityCount`
     */
    fun pendingActivityClassName(slot: Int, index: Int): String =
        "$COMPONENT_PACKAGE.GuestProxyActivity${slot}_$index"

    /** True for any spare proxy activity name, in any slot. */
    fun isPendingActivity(className: String): Boolean =
        className.startsWith("$COMPONENT_PACKAGE.GuestProxyActivity") && className.contains('_')

    fun processName(slot: Int): String = "$PROCESS_PREFIX$slot"

    fun serviceClassName(slot: Int): String = "$COMPONENT_PACKAGE.GuestProxyService$slot"

    fun activityClassName(slot: Int): String = "$COMPONENT_PACKAGE.GuestProxyActivity$slot"

    fun providerClassName(slot: Int): String = "$COMPONENT_PACKAGE.GuestProxyProvider$slot"

    fun receiverClassName(slot: Int): String = "$COMPONENT_PACKAGE.GuestProxyReceiver$slot"

    /**
     * Authority of the slot's content provider, which is how the host reaches a process that
     * has not started yet (the platform instantiates the provider while forking the process).
     */
    fun providerAuthority(hostPackage: String, slot: Int): String =
        "$hostPackage.reclone.guest.provider.$slot"

    /** Index encoded in a `:guestN` process name, or -1 when the name is not a guest process. */
    fun slotFromProcessName(processName: String): Int {
        if (!processName.startsWith(PROCESS_PREFIX)) return -1
        return processName.removePrefix(PROCESS_PREFIX).toIntOrNull() ?: -1
    }

    const val PROCESS_PREFIX = ":guest"
}
