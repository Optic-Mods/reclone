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

    fun isValidSlot(slot: Int): Boolean = slot in 0 until slotCount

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
