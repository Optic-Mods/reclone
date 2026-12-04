package io.reclone.engine.runtime

import android.content.Context
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess

/**
 * Guest-facing framework facade.
 *
 * Today it owns process identity and lifecycle callbacks. Framework *hooking*
 * (AMS/PMS redirection, native shims) is intentionally not implemented: adding
 * it here will not change the host-side [io.reclone.engine.api.VirtualEngine] API.
 */
object VirtualFramework {
    fun initialize(
        context: Context,
        info: GuestProcessInfo,
        guest: IGuestProcess,
        callback: IGuestCallback
    ): Boolean = GuestFramework.attach(context, info, guest, callback)

    fun currentInfo(): GuestProcessInfo? = GuestFramework.info

    fun isAttached(): Boolean = GuestFramework.host != null

    fun onGuestAttached(listener: (GuestProcessInfo) -> Unit) {
        GuestFramework.onAttached(listener)
    }

    fun shutdown(context: Context) = GuestFramework.detach(context)
}
