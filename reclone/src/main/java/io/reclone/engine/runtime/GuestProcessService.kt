package io.reclone.engine.runtime

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import io.reclone.engine.diagnostics.Log
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.ipc.PermissionRequest
import io.reclone.engine.runtime.guest.GuestInstrumentation
import io.reclone.engine.runtime.guest.GuestPermissionState

/**
 * Runs inside one of the :guestN processes. It reports its real pid/process name
 * to the host and exposes an AIDL handle the host can stop.
 */
open class GuestProcessService : Service() {

    private var processInfo = GuestProcessInfo(-1, "", 0, Process.myPid(), "", "")

    private val guestBinder = object : IGuestProcess.Stub() {
        override fun getSlotId(): Int = processInfo.slotId

        override fun getInfo(): GuestProcessInfo = processInfo

        override fun stop() {
            stopSelf()
        }

        override fun onLaunchResult(sessionId: Int, success: Boolean, message: String?) {
            runCatching { GuestFramework.host?.reportLaunchResult(sessionId, success, message.orEmpty()) }
                .onFailure { Log.w(TAG, "reportLaunchResult failed", it) }
        }

        override fun onPermissionRequest(
            sessionId: Int,
            requestId: Int,
            permissions: Array<out String>?
        ) {
            val request = PermissionRequest(
                sessionId,
                requestId,
                processInfo.packageName,
                processInfo.userId,
                permissions ?: emptyArray()
            )
            runCatching { GuestFramework.host?.requestGuestPermission(request) }
                .onFailure { Log.w(TAG, "requestGuestPermission failed", it) }
        }

        override fun onPermissionResult(
            sessionId: Int,
            requestId: Int,
            permissions: Array<out String>?,
            grantResults: IntArray?
        ) {
            // The decision has to land in the guest's own state *and* reach the activity that is
            // waiting for it, exactly like a platform result.
            GuestPermissionState.apply(permissions, grantResults)
            GuestInstrumentation.deliverPermissionResult(
                requestId,
                permissions ?: emptyArray(),
                grantResults ?: IntArray(0)
            )
        }

        override fun onSessionCancelled(sessionId: Int, reason: String?) {
            Log.i(TAG, "session $sessionId cancelled: ${reason.orEmpty()}")
            stopSelf()
        }
    }

    private val callback = object : IGuestCallback.Stub() {
        override fun onAttached(info: GuestProcessInfo?) {
            // Registration is already complete on the host side; nothing to do here yet.
        }

        override fun onStopRequested() {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        val slotId = intent.getIntExtra(EXTRA_SLOT_ID, -1)
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: return START_NOT_STICKY
        if (slotId <= 0) return START_NOT_STICKY

        // GuestProcessInfo is a Java parcelable: positional args only.
        processInfo = GuestProcessInfo(
            slotId,
            packageName,
            intent.getIntExtra(EXTRA_USER_ID, 0),
            Process.myPid(),
            intent.getStringExtra(EXTRA_PROCESS_NAME).orEmpty(),
            intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        )
        if (!VirtualFramework.initialize(this, processInfo, guestBinder, callback)) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = guestBinder

    override fun onDestroy() {
        VirtualFramework.shutdown(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SLOT_ID = "io.reclone.engine.extra.SLOT_ID"
        const val EXTRA_PACKAGE_NAME = "io.reclone.engine.extra.PACKAGE_NAME"
        const val EXTRA_USER_ID = "io.reclone.engine.extra.USER_ID"
        const val EXTRA_TOKEN = "io.reclone.engine.extra.TOKEN"
        const val EXTRA_PROCESS_NAME = "io.reclone.engine.extra.PROCESS_NAME"

        private const val TAG = "ReCloneGuestService"
    }
}

/** Each alias is declared with a distinct android:process in the library manifest. */
class GuestProcessSlot0 : GuestProcessService()
class GuestProcessSlot1 : GuestProcessService()
class GuestProcessSlot2 : GuestProcessService()
class GuestProcessSlot3 : GuestProcessService()
